package zone.hory.spotlight.core

import kotlin.math.ceil

object MiningEstimate {
    /** Survival break ticks at constant conditions; null means no finite estimate. No repeat-break delay. */
    fun ticks(hardness: Float, speed: Float, correctToolForDrops: Boolean): Long? {
        if (!hardness.isFinite() || hardness < 0f || speed.isNaN() || speed <= 0f) return null
        if (hardness == 0f) return 1L
        // Keep native float division before rounding fractional ticks upward.
        val progress = speed / hardness / if (correctToolForDrops) 30f else 100f
        if (progress <= 0f) return null
        val ticks = ceil(1.0 / progress.toDouble()).coerceAtLeast(1.0)
        return ticks.takeIf { it.isFinite() && it < Long.MAX_VALUE.toDouble() }?.toLong()
    }
}
