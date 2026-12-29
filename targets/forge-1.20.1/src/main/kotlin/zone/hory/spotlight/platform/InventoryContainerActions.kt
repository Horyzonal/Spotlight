package zone.hory.spotlight.platform

import zone.hory.spotlight.core.InventorySource
import zone.hory.spotlight.core.SavedLocation
import zone.hory.spotlight.ui.LocationEditScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.ChunkStatus
import java.util.UUID

internal data class InventoryContainerTarget(val key: String, val name: String, val dimension: String, val x: Int, val y: Int, val z: Int)

internal fun inventoryContainerCompatible(block: Block, type: MenuType<*>): Boolean = when (block) {
    Blocks.CHEST, Blocks.TRAPPED_CHEST -> type == MenuType.GENERIC_9x3 || type == MenuType.GENERIC_9x6
    Blocks.BARREL, Blocks.ENDER_CHEST -> type == MenuType.GENERIC_9x3
    Blocks.HOPPER -> type == MenuType.HOPPER
    Blocks.DISPENSER, Blocks.DROPPER -> type == MenuType.GENERIC_3x3
    Blocks.FURNACE -> type == MenuType.FURNACE
    Blocks.BLAST_FURNACE -> type == MenuType.BLAST_FURNACE
    Blocks.SMOKER -> type == MenuType.SMOKER
    Blocks.BREWING_STAND -> type == MenuType.BREWING_STAND
    else -> block is net.minecraft.world.level.block.ShulkerBoxBlock && type == MenuType.SHULKER_BOX
}

internal fun inventoryContainerTarget(pos: BlockPos?, menu: AbstractContainerMenu): InventoryContainerTarget? {
    if (pos == null) return null
    val client = Minecraft.getInstance()
    val player = client.player ?: return null
    val level = client.level ?: return null
    if (player.containerMenu !== menu || player.distanceToSqr(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5) > 100) return null
    val chunk = level.chunkSource.getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false) ?: return null
    val state = chunk.getBlockState(pos)
    val block = state.block
    if (!inventoryContainerCompatible(block, menu.type)) return null
    var origin = pos
    if (block is net.minecraft.world.level.block.ChestBlock && state.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
        val partner = pos.relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(state))
        val other = level.chunkSource.getChunk(partner.x shr 4, partner.z shr 4, ChunkStatus.FULL, false)?.getBlockState(partner)
        if (other?.block != block) return null
        if (partner.x < origin.x || (partner.x == origin.x && partner.z < origin.z)) origin = partner
    }
    val dimension = level.dimension().location().toString()
    val blockId = BuiltInRegistries.BLOCK.getKey(block).toString()
    return InventoryContainerTarget("block|$dimension|${origin.x}|${origin.y}|${origin.z}|$blockId", block.name.string,
        dimension, origin.x, origin.y, origin.z)
}

internal fun inventoryTargetBlockId(source: InventorySource): String? {
    val parts = source.key.split('|')
    if (parts.size != 6 || parts[0] != "block" || parts[1] != source.dimension ||
        parts[2].toIntOrNull() != source.x || parts[3].toIntOrNull() != source.y || parts[4].toIntOrNull() != source.z) return null
    return parts[5].takeIf { net.minecraft.resources.ResourceLocation.tryParse(it) != null }
}

internal fun sameInventoryContainerLocation(a: InventorySource, b: InventorySource): Boolean =
    inventoryTargetBlockId(a) != null && inventoryTargetBlockId(b) != null &&
        a.dimension == b.dimension && a.x == b.x && a.y == b.y && a.z == b.z

internal fun inventoryTargetReason(source: InventorySource, dimension: String, loadedBlockId: String?): String? = when {
    source.x == null || source.y == null || source.z == null || inventoryTargetBlockId(source) == null -> "Container location unknown; reopen it from its block to locate it"
    source.dimension != dimension -> "Container is in ${source.dimension}; travel there first"
    loadedBlockId == null -> "Container chunk is not loaded; Spotlight will not load it"
    loadedBlockId != inventoryTargetBlockId(source) -> "Container block changed; reopen it to refresh the index"
    else -> null
}

internal fun inventoryContainersWithItem(sources: List<InventorySource>, itemId: String): List<InventorySource> =
    sources.filter { inventoryTargetBlockId(it) != null && it.items.any { item -> item.id == itemId && item.count > 0 } }
        .distinctBy { it.key }

internal fun inventoryContainerInReach(distanceSquared: Double, reach: Double): Boolean =
    distanceSquared.isFinite() && distanceSquared >= 0 && reach.isFinite() && reach >= 0 && distanceSquared <= reach * reach

internal object InventoryContainerActions {
    fun activate(source: InventorySource, itemId: String) {
        val client = Minecraft.getInstance()
        val player = requireNotNull(client.player) { "Join a world first" }
        val target = current(source)
        require(target.items.any { it.id == itemId && it.count > 0 }) { "Item no longer indexed in this container; search again" }
        val pos = loaded(target)
        FindTargets.highlightBlock(pos)
        client.gui.chat.addMessage(BlockHitActions.message(
            "${target.name} · $itemId at ${pos.x}, ${pos.y}, ${pos.z}. Indexed contents may be stale.", pos, "[Look at container]"))
        if (target.live && target.key != "player") {
            InventorySearchIndex.open(target, requireNotNull(client.screen))
            return
        }
        val hit = interactionHit(pos)
        // An empty hand prevents a failed container interaction from placing or using a held item.
        val hand = net.minecraft.world.InteractionHand.entries.firstOrNull { player.getItemInHand(it).isEmpty }
        val gameMode = client.gameMode
        player.closeContainer()
        client.setScreen(null)
        if (hit != null && hand != null && !player.isSecondaryUseActive && gameMode != null) {
            LookActions.at(hit.location.x, hit.location.y, hit.location.z)
            gameMode.useItemOn(player, hand, hit)
        } else if (hit != null && hand == null) {
            notifySpotlight("Container highlighted; free one hand to open it without using a held item")
        }
    }

    private fun interactionHit(pos: BlockPos): net.minecraft.world.phys.BlockHitResult? {
        val client = Minecraft.getInstance()
        val player = client.player ?: return null
        val level = client.level ?: return null
        val from = player.eyePosition
        val to = net.minecraft.world.phys.Vec3.atCenterOf(pos)
        if (!inventoryContainerInReach(from.distanceToSqr(to), (if (player.abilities.instabuild) 5.0 else 4.5))) return null
        val blocks = object : net.minecraft.world.level.BlockGetter {
            override fun getHeight() = level.height
            override fun getMinBuildHeight() = level.minBuildHeight
            override fun getBlockEntity(position: BlockPos): net.minecraft.world.level.block.entity.BlockEntity? = null
            override fun getBlockState(position: BlockPos) = level.chunkSource.getChunk(position.x shr 4, position.z shr 4, ChunkStatus.FULL, false)
                ?.getBlockState(position) ?: Blocks.BEDROCK.defaultBlockState()
            override fun getFluidState(position: BlockPos) = getBlockState(position).fluidState
        }
        return blocks.clip(net.minecraft.world.level.ClipContext(from, to, net.minecraft.world.level.ClipContext.Block.OUTLINE,
            net.minecraft.world.level.ClipContext.Fluid.NONE, player)).takeIf {
            it.type == net.minecraft.world.phys.HitResult.Type.BLOCK && it.blockPos == pos &&
                inventoryContainerInReach(from.distanceToSqr(it.location), (if (player.abilities.instabuild) 5.0 else 4.5))
        }
    }

    fun findItem(itemId: String) {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val matches = inventoryContainersWithItem(InventorySearchIndex.sources(), itemId)
        require(matches.isNotEmpty()) { "No indexed containers contain $itemId; open containers to index their items" }
        val dimension = level.dimension().location().toString()
        val loaded = matches.filter { it.dimension == dimension }.mapNotNull { source ->
            val pos = BlockPos(requireNotNull(source.x), requireNotNull(source.y), requireNotNull(source.z))
            val id = level.chunkSource.getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false)?.getBlockState(pos)?.block
                ?.let { BuiltInRegistries.BLOCK.getKey(it).toString() }
            pos.takeIf { inventoryTargetReason(source, dimension, id) == null }
        }.sortedBy { player.distanceToSqr(it.x + 0.5, it.y + 0.5, it.z + 0.5) }
        require(loaded.isNotEmpty()) {
            "${matches.size} indexed container(s) contain $itemId, but none are loaded in this dimension; use result locations"
        }
        FindTargets.highlightBlocks(loaded)
        val nearest = loaded.first()
        LookActions.at(nearest.x + 0.5, nearest.y + 0.5, nearest.z + 0.5)
        notifySpotlight("Glowing ${minOf(loaded.size, 64)} containers for 15s; nearest at ${nearest.x}, ${nearest.y}, ${nearest.z}. Indexed contents may be stale.")
    }
    private fun current(source: InventorySource): InventorySource = requireNotNull(InventorySearchIndex.sources().firstOrNull {
        it.key == source.key && it.dimension == source.dimension
    }) { "Container result is no longer in this world/server index; search again" }

    private fun loaded(source: InventorySource): BlockPos {
        val level = requireNotNull(Minecraft.getInstance().level) { "Join a world first" }
        val target = current(source)
        val pos = if (target.x != null && target.y != null && target.z != null) BlockPos(target.x, target.y, target.z) else null
        val blockId = pos?.takeIf { target.dimension == Spotlight.dimension() }?.let {
            level.chunkSource.getChunk(it.x shr 4, it.z shr 4, ChunkStatus.FULL, false)?.getBlockState(it)?.block
        }?.let { BuiltInRegistries.BLOCK.getKey(it).toString() }
        require(inventoryTargetReason(target, Spotlight.dimension(), blockId) == null) {
            inventoryTargetReason(target, Spotlight.dimension(), blockId).orEmpty()
        }
        return requireNotNull(pos)
    }

    fun highlight(source: InventorySource) {
        val pos = loaded(source)
        FindTargets.highlightBlock(pos)
        notifySpotlight("Highlighting ${source.name} at ${pos.x}, ${pos.y}, ${pos.z} for 15s")
    }

    fun look(source: InventorySource) {
        val pos = loaded(source)
        LookActions.at(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
    }

    fun location(source: InventorySource, parent: Screen) {
        val target = current(source)
        require(inventoryTargetBlockId(target) != null) { "Container location unknown; reopen it from its block" }
        Minecraft.getInstance().setScreen(LocationEditScreen(parent, SavedLocation(UUID.randomUUID().toString(),
            target.name.take(100), requireNotNull(target.x).toDouble(), requireNotNull(target.y).toDouble(),
            requireNotNull(target.z).toDouble(), target.dimension, Spotlight.scope())))
    }

    fun copyLocation(source: InventorySource) {
        val target = current(source)
        require(inventoryTargetBlockId(target) != null) { "Container location unknown; reopen it from its block" }
        SpotlightClipboard.copy("${target.x} ${target.y} ${target.z} ${target.dimension}")
    }
}
