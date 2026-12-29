package zone.hory.spotlight.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow

/** Loader-independent timing. Keep worktree copies byte-identical to this canonical source. */
internal object AnimationTiming {
    const val SCREEN_MS = 220f
    const val DROP_MS = 140f
    const val WIRE_MS = 200f
    const val CONTENT_MS = 200f
    const val ROW_MS = 120f
    const val ROW_GAP_MS = 16f
    const val EXIT_MS = 350f

    fun elapsed(startNanos: Long, nowNanos: Long, speed: Float = 1f): Float =
        ((nowNanos - startNanos) / 1_000_000f).coerceAtLeast(0f) * speed.coerceAtLeast(0f)

    fun progress(elapsed: Float, durationMs: Float, delayMs: Float = 0f): Float = when {
        elapsed < delayMs -> 0f
        durationMs <= 0f -> 1f
        else -> ((elapsed - delayMs) / durationMs).coerceIn(0f, 1f)
    }

    fun easeOutCubic(t: Float): Float = 1f - (1f - t.coerceIn(0f, 1f)).pow(3)
    fun easeInCubic(t: Float): Float = t.coerceIn(0f, 1f).pow(3)
    fun easeInOutSine(t: Float): Float = -(cos(PI.toFloat() * t.coerceIn(0f, 1f)) - 1f) / 2f
    fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f
        val x = t.coerceIn(0f, 1f) - 1f
        return 1f + (c1 + 1f) * x.pow(3) + c1 * x.pow(2)
    }
    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
    fun lerpColor(a: Int, b: Int, t: Float): Int {
        var color = 0
        for (shift in 0..24 step 8) {
            val channel = lerp(((a ushr shift) and 255).toFloat(), ((b ushr shift) and 255).toFloat(), t).toInt()
            color = color or (channel shl shift)
        }
        return color
    }

    fun reveal(elapsed: Float, durationMs: Float, delayMs: Float = 0f): Float =
        easeOutCubic(progress(elapsed, durationMs, delayMs))

    // Text starts only after the panel lands; stagger remains relative to that landing.
    fun contentDelay(dropMs: Float, staggerDelayMs: Float): Float = maxOf(dropMs, staggerDelayMs)
    fun entranceDuration(dropMs: Float, wireMs: Float, staggerDelayMs: Float): Float =
        maxOf(dropMs, wireMs, contentDelay(dropMs, staggerDelayMs) + CONTENT_MS)

    fun rowAlpha(elapsed: Float, index: Int, dropMs: Float, staggerDelayMs: Float, riseMs: Float, gapMs: Float): Float =
        reveal(elapsed, riseMs, contentDelay(dropMs, staggerDelayMs) + index.coerceAtLeast(0) * gapMs)

    fun exitContent(t: Float): Float = 1f - easeInCubic(progress(t, 0.3f))
    fun exitCurtain(t: Float): Float = 1f - easeInOutSine(progress(t, 0.6f, 0.1f))
    fun exitWire(t: Float): Float = 1f - easeOutCubic(progress(t, 0.4f, 0.6f))
}
