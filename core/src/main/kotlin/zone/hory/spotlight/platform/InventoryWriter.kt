package zone.hory.spotlight.platform

import zone.hory.spotlight.core.InventoryIndexStore
import zone.hory.spotlight.core.InventorySource
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Lifecycle operations synchronize on this writer. Tick submissions never wait for disk I/O. */
internal class InventoryWriter(private val sameLocation: (InventorySource, InventorySource) -> Boolean) {
    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "spotlight-inventory-cache").apply { isDaemon = true } })
    @Volatile var generation = 0L
        private set
    data class Result(val generation: Long, val sources: List<InventorySource>, val error: String?)
    private val completed = AtomicReference<Result?>()
    private val log = System.getLogger("spotlight-inventory")

    fun invalidate() {
        generation++
        executor.queue.clear()
        completed.set(null)
    }

    fun poll() = completed.getAndSet(null)?.takeIf { it.generation == generation }

    fun submit(target: InventoryIndexStore, saved: InventorySource): Boolean {
        executor.queue.removeIf { it is Observation && it.saved.key == saved.key }
        return try {
            executor.execute(Observation(generation, target, saved))
            true
        } catch (_: RejectedExecutionException) { false }
    }

    // Only value snapshots cross threads. Never queue a menu, player, ItemStack or client callback.
    private inner class Observation(val epoch: Long, val target: InventoryIndexStore, val saved: InventorySource) : Runnable {
        override fun run() = synchronized(this@InventoryWriter) {
            if (epoch != generation) return@synchronized
            val error = try {
                val replaced = target.sources.any { it.key != saved.key && sameLocation(it, saved) }
                if (replaced) target.replace(target.sources.filterNot { it.key == saved.key || sameLocation(it, saved) } + saved) { generation != epoch }
                else target.upsert(saved)
                null
            } catch (failure: Exception) {
                if (epoch != generation) return@synchronized
                log.log(System.Logger.Level.WARNING, "Cannot persist inventory observation", failure)
                "Inventory save failed: ${failure.message}. Reopen after resolving the issue or reconnect."
            }
            if (epoch == generation) completed.updateAndGet { prior ->
                Result(epoch, target.sources, error ?: prior?.takeIf { it.generation == epoch }?.error)
            }
        }
    }

    fun stop() {
        executor.shutdown()
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow()
                log.log(System.Logger.Level.WARNING, "Inventory writer stopped after 2 seconds; pending observations may not have been saved")
            }
        } catch (_: InterruptedException) {
            executor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }
}
