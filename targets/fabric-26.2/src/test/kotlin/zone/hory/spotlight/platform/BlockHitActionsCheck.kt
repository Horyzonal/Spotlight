package zone.hory.spotlight.platform

import java.lang.ref.WeakReference
import java.util.UUID


object BlockHitActionsCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val level = Any()
        val cache = BlockHitActions.HitCache()
        val hit = BlockHitActions.Hit("world", "minecraft:overworld", WeakReference(level),
            -32, -60, 48, "minecraft:diamond_ore", "Diamond Ore")
        val token = cache.put(hit)
        fun resolve(value: String = token.toString(), scope: String = hit.scope,
            dimension: String = hit.dimension, world: Any = level, block: String? = hit.blockId) =
            cache.resolve(value, scope, dimension, world) { block }
        fun rejected(action: () -> Unit) {
            check(runCatching(action).exceptionOrNull() is IllegalArgumentException)
        }
        check(resolve() === hit)
        rejected { resolve("not-a-token") }
        rejected { resolve(UUID.randomUUID().toString()) }
        rejected { resolve(scope = "other-world") }
        rejected { resolve(dimension = "minecraft:the_nether") }
        rejected { resolve(world = Any()) }
        rejected { resolve(block = null) }
        rejected { resolve(block = "minecraft:stone") }
        rejected { resolve("$token; say injected") }
        for (action in listOf("highlight", "location", "look", "batch")) {
            check(BlockHitActions.command(action, token) == "/spotlight:hit $action $token")
        }
        rejected { BlockHitActions.command("say injected", token) }
        val retained = (1..31).map { cache.put(hit) }
        check(resolve() === hit)
        val newest = cache.put(hit)
        rejected { resolve() }
        retained.forEach { check(resolve(it.toString()) === hit) }
        check(resolve(newest.toString()) === hit)
        cache.clear()
        rejected { resolve(newest.toString()) }
        val expired = cache.put(hit.copy(level = WeakReference<Any>(null)))
        rejected { resolve(expired.toString()) }
        val batches = BlockHitActions.BatchCache()
        val targets = (0 until 64).map { hit.copy(x = it) }.toMutableList()
        val batch = batches.put(targets)
        targets.clear()
        fun batchResolve(value: String = batch.toString(), scope: String = hit.scope,
            dimension: String = hit.dimension, world: Any = level, valid: (BlockHitActions.Hit) -> String? = { it.blockId }) =
            batches.resolve(value, scope, dimension, world, valid)
        check(batchResolve().size == 64)
        check(batchResolve(valid = { if (it.x % 2 == 0) it.blockId else null }).size == 32)
        rejected { batchResolve(valid = { null }) }
        rejected { batchResolve("invalid") }
        rejected { batchResolve(scope = "other-world") }
        rejected { batchResolve(dimension = "minecraft:the_nether") }
        rejected { batchResolve(world = Any()) }
        rejected { batches.put(emptyList()) }
        rejected { batches.put(List(65) { hit }) }
        rejected { batches.put(listOf(hit, hit.copy(scope = "other"))) }
        repeat(7) { batches.put(listOf(hit)) }
        check(batchResolve().size == 64)
        batches.put(listOf(hit))
        rejected { batchResolve() }
        val newestBatch = batches.put(listOf(hit))
        batches.clear()
        rejected { batchResolve(newestBatch.toString()) }
        println("BlockHitActionsCheck passed: single/batch tokens, bounds, stale world/dimension/registry, partial batches, clear, command safety")
    }
}
