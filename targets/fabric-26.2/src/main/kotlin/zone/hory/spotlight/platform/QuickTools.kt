package zone.hory.spotlight.platform


import net.minecraft.client.Minecraft
import net.minecraft.world.entity.item.ItemEntity

import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult

internal fun quickMarkerDirection(dx: Double, dy: Double, dz: Double): String {
    val horizontal = if (dx * dx + dz * dz < 0.25) "here" else {
        val bearing = Math.toDegrees(kotlin.math.atan2(dx, -dz))
        listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[(kotlin.math.floor((bearing + 360 + 22.5) / 45).toInt()) % 8]
    }
    return "$horizontal · ΔY ${kotlin.math.round(dy).toInt()}"
}

/** Direct actions; parent owns tick and HUD hooks. */
object QuickTools {
    val actions: Map<String, String> = linkedMapOf(
        "inspect" to "Inspect targeted block / held item",
        "find_held" to "Find held item in indexed containers",
        "find_dropped" to "Highlight nearest matching dropped item within 32 blocks",
        "copy_coords" to "Copy coordinates",
        "copy_block_id" to "Copy targeted block ID",
        "return_marker" to "Set / show return marker",
        "hotbar_tool" to "Select suitable hotbar tool"
    )
    private class World(val level: Any, val player: Any, val connection: Any) {
        fun valid(): Boolean {
            val client = Minecraft.getInstance()
            return client.level === level && client.player === player && client.connection === connection &&
                client.player?.isDeadOrDying == false
        }
    }
    private var world: World? = null
    private var marker: BlockPos? = null
    private var peekLines = emptyList<String>()
    private var peekUntil = 0L

    fun clear() {
        peekLines = emptyList()
        peekUntil = 0L
    }

    fun clearMarker() {
        marker = null
    }

    fun execute(id: String) {
        require(id in actions) { "Unknown quick action: $id" }
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val connection = requireNotNull(client.connection) { "Join a world first" }
        require(!player.isDeadOrDying) { "Respawn first" }
        tick()
        val context = World(level, player, connection)
        world = context
        val perform = snapshot(id)
        client.gui.setScreen(null)
        require(context.valid()) { "World changed; run command again" }
        perform()
    }

    private fun gameplay(): Boolean {
        val client = Minecraft.getInstance()
        return world?.valid() == true && client.isWindowActive &&
            client.gui.screen() == null && client.gui.overlay() == null
    }

    fun tick() {
        if (world?.valid() != true) {
            clear()
            marker = null
            world = null
        }
    }

    fun hudLines(): List<String> {
        if (!gameplay()) return emptyList()
        return buildList {
            if (System.nanoTime() < peekUntil) addAll(peekLines)
            marker?.let { pos ->
                val player = requireNotNull(Minecraft.getInstance().player)
                val distance = kotlin.math.sqrt(player.distanceToSqr(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)).toInt()
                val direction = quickMarkerDirection(pos.x + 0.5 - player.x, pos.y + 0.5 - player.y, pos.z + 0.5 - player.z)
                add("Return marker: ${pos.x} ${pos.y} ${pos.z} · $distance blocks · $direction")
            }
        }
    }

    private fun snapshot(id: String): () -> Unit {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level)
        val player = requireNotNull(client.player)
        val hit = (client.hitResult as? BlockHitResult)?.takeIf { it.type == HitResult.Type.BLOCK }
        val pos = hit?.blockPos?.immutable()
        val state = pos?.let { level.chunkSource.getChunk(it.x shr 4, it.z shr 4, ChunkStatus.FULL, false)?.getBlockState(it) }
        val blockId = state?.let { BuiltInRegistries.BLOCK.getKey(it.block).toString() }
        val held = player.mainHandItem.copy()
        val origin = player.blockPosition().immutable()
        val dimension = level.dimension().identifier().toString()
        return when (id) {
            "inspect" -> {
                val lines = buildList {
                    if (state != null) {
                        add("Block: $blockId · ${pos.x} ${pos.y} ${pos.z} · $dimension")
                        add("State: $state")
                    }
                    if (!held.isEmpty) addAll(ContextTools.facts(held))
                }
                require(lines.isNotEmpty()) { "Aim at a loaded block or hold an item" }
                ({ peekLines = lines.take(6); peekUntil = System.nanoTime() + 5_000_000_000L })
            }
            "find_held" -> {
                require(!held.isEmpty) { "Hold an item first" }
                val itemId = BuiltInRegistries.ITEM.getKey(held.item).toString()
                require(inventoryContainersWithItem(InventorySearchIndex.sources(), itemId).isNotEmpty()) {
                    "No indexed containers contain $itemId; open containers to index them"
                }
                ({ InventoryContainerActions.findItem(itemId) })
            }
            "find_dropped" -> {
                require(!held.isEmpty) { "Hold an item first" }
                val start = player.position()
                val itemId = BuiltInRegistries.ITEM.getKey(held.item).toString()
                val nearest = level.entitiesForRendering().filterIsInstance<ItemEntity>()
                    .filter { it.isAlive && it.item.item == held.item && it.distanceToSqr(start) <= 32.0 * 32.0 }
                    .minByOrNull { it.distanceToSqr(start) }
                val target = requireNotNull(nearest) { "No loaded dropped $itemId within 32 blocks" }
                ({
                    require(target.isAlive && target.item.item == held.item && target.distanceToSqr(player) <= 32.0 * 32.0) {
                        "Dropped item changed or moved out of range; run command again"
                    }
                    FindTargets.entities("uuid:${target.uuid}")
                })
            }
            "copy_coords" -> {
                val target = if (state != null) requireNotNull(pos) else origin
                val text = "${target.x} ${target.y} ${target.z} $dimension"
                ({ SpotlightClipboard.copy(text); notifySpotlight("Copied $text") })
            }
            "copy_block_id" -> {
                val text = requireNotNull(blockId) { "Aim at a loaded block" }
                ({ SpotlightClipboard.copy(text); notifySpotlight("Copied $text") })
            }
            "return_marker" -> {
                val saved = marker
                if (saved == null) ({ marker = origin; notifySpotlight("Return marker set: ${origin.x} ${origin.y} ${origin.z}") })
                else ({
                    require(level.chunkSource.getChunk(saved.x shr 4, saved.z shr 4, ChunkStatus.FULL, false) != null) {
                        "Return marker chunk is not loaded; coordinates remain in HUD"
                    }
                    FindTargets.highlightBlock(saved)
                    notifySpotlight("Return marker highlighted for 15s · ${quickMarkerDirection(saved.x + 0.5 - player.x, saved.y + 0.5 - player.y, saved.z + 0.5 - player.z)}; camera unchanged")
                })
            }
            "hotbar_tool" -> {
                val targetState = requireNotNull(state) { "Aim at a loaded block" }
                val targetPos = requireNotNull(pos)
                require(!targetState.isAir && targetState.getDestroySpeed(level, targetPos) >= 0) { "Block cannot be mined" }
                val slot = (0..8).filter { slot ->
                    val stack = player.inventory.getItem(slot)
                    !stack.isEmpty && (!stack.isDamageableItem || stack.maxDamage - stack.damageValue > 2) &&
                        (!targetState.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(targetState))
                }.maxByOrNull { player.inventory.getItem(it).getDestroySpeed(targetState) }
                require(slot != null && player.inventory.getItem(slot).getDestroySpeed(targetState) > 1f) { "No suitable hotbar tool" }
                val tool = player.inventory.getItem(slot).copy()
                val selectedSlot = player.inventory.selectedSlot
                ({
                    val current = level.chunkSource.getChunk(targetPos.x shr 4, targetPos.z shr 4, ChunkStatus.FULL, false)?.getBlockState(targetPos)
                    require(current == targetState) { "Target block changed or unloaded" }
                    require(player.inventory.selectedSlot == selectedSlot && ItemStack.matches(player.inventory.getItem(slot), tool)) { "Hotbar changed; run command again" }
                    require(player.containerMenu === player.inventoryMenu) { "Close container first" }
                    player.inventory.selectedSlot = slot
                    notifySpotlight("Selected hotbar ${slot + 1}: ${tool.hoverName.string}")
                })
            }
            else -> error("Unknown quick action: $id")
        }
    }
}
