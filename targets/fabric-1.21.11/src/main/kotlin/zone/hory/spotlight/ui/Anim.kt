package zone.hory.spotlight.ui

import zone.hory.spotlight.core.AnimationTiming

internal val animationsEnabled: Boolean get() = zone.hory.spotlight.platform.Spotlight.spotlightSettings?.animations != false
internal val animationSpeed get() = (zone.hory.spotlight.platform.Spotlight.spotlightSettings?.animationSpeed ?: 100) / 100f
private fun animationElapsed(startNanos: Long, nowNanos: Long = System.nanoTime()) =
    AnimationTiming.elapsed(startNanos, nowNanos, animationSpeed)

internal object Anim {
    fun easeOutCubic(t: Float): Float = AnimationTiming.easeOutCubic(t)
    fun easeOutBack(t: Float): Float = AnimationTiming.easeOutBack(t)
    fun easeInOutSine(t: Float): Float = AnimationTiming.easeInOutSine(t)
    fun easeInCubic(t: Float): Float = AnimationTiming.easeInCubic(t)
    fun lerp(a: Float, b: Float, t: Float): Float = AnimationTiming.lerp(a, b, t)
    fun lerpColor(a: Int, b: Int, t: Float): Int = AnimationTiming.lerpColor(a, b, t)
    fun now(): Float = (System.nanoTime() % 1_000_000_000_000L) / 1_000_000f
}

internal class AnimFloat(private val durationMs: Float = 200f, private val easing: (Float) -> Float = Anim::easeOutCubic) {
    private var startNanos: Long? = null
    private var from = 0f
    private var to = 0f
    var value = 0f; private set
    val active get() = animationsEnabled && startNanos?.let { animationElapsed(it) < durationMs } == true
    fun snap(target: Float) { from = target; to = target; value = target; startNanos = null }
    fun animate(target: Float) {
        if (!animationsEnabled) { snap(target); return }
        if (target == to) return
        tick()
        from = value; to = target; startNanos = System.nanoTime()
    }
    fun tick(nowNanos: Long = System.nanoTime()) {
        val start = startNanos
        if (!animationsEnabled || start == null) { value = to; return }
        val t = AnimationTiming.progress(animationElapsed(start, nowNanos), durationMs)
        value = Anim.lerp(from, to, easing(t))
        if (t >= 1f) startNanos = null
    }
}

internal class ScreenEntrance {
    private val startNanos = System.nanoTime()
    var alpha = 0f; private set
    var offsetY = 12f; private set
    fun tick(nowNanos: Long = System.nanoTime()) {
        val t = if (animationsEnabled) AnimationTiming.reveal(animationElapsed(startNanos, nowNanos), AnimationTiming.SCREEN_MS) else 1f
        alpha = t
        offsetY = 12f * (1f - t)
    }
    fun applyColor(argb: Int): Int = Anim.lerpColor(argb and 0x00FFFFFF, argb, alpha)
}

internal class CurtainEntrance(
    private val dropMs: Float = AnimationTiming.DROP_MS,
    private val wireMs: Float = AnimationTiming.WIRE_MS,
    private val staggerDelayMs: Float = 0f,
    private val rowRiseMs: Float = AnimationTiming.ROW_MS,
    private val rowGapMs: Float = AnimationTiming.ROW_GAP_MS,
) {
    private val startNanos = System.nanoTime()
    var elapsed = 0f; private set
    var curtain = 0f; private set
    var wire = 0f; private set
    var contentAlpha = 0f; private set
    fun rowAlpha(index: Int): Float = if (!animationsEnabled) 1f else
        AnimationTiming.rowAlpha(elapsed, index, dropMs, staggerDelayMs, rowRiseMs, rowGapMs)
    fun rowOffset(index: Int): Float = 6f * (1f - rowAlpha(index))
    fun tick(nowNanos: Long = System.nanoTime()) {
        elapsed = animationElapsed(startNanos, nowNanos)
        if (!animationsEnabled) { curtain = 1f; wire = 1f; contentAlpha = 1f; return }
        curtain = AnimationTiming.reveal(elapsed, dropMs)
        wire = AnimationTiming.reveal(elapsed, wireMs)
        contentAlpha = AnimationTiming.reveal(elapsed, AnimationTiming.CONTENT_MS, AnimationTiming.contentDelay(dropMs, staggerDelayMs))
    }
    val done get() = !animationsEnabled || elapsed >= AnimationTiming.entranceDuration(dropMs, wireMs, staggerDelayMs)
}

internal class CurtainExit(private val durationMs: Float = AnimationTiming.EXIT_MS) {
    private val startNanos = System.nanoTime()
    var curtain = 1f; private set
    var wire = 1f; private set
    var contentAlpha = 1f; private set
    val done get() = !animationsEnabled || animationElapsed(startNanos) >= durationMs
    fun tick(nowNanos: Long = System.nanoTime()) {
        if (!animationsEnabled) { contentAlpha = 0f; curtain = 0f; wire = 0f; return }
        val t = AnimationTiming.progress(animationElapsed(startNanos, nowNanos), durationMs)
        contentAlpha = AnimationTiming.exitContent(t)
        curtain = AnimationTiming.exitCurtain(t)
        wire = AnimationTiming.exitWire(t)
    }
}

internal class StaggerReveal(private val riseMs: Float = 300f, private val beatMs: Float = 28f, private val maxChildren: Int = 16) {
    private val startNanos = System.nanoTime()
    fun alpha(index: Int): Float {
        if (!animationsEnabled) return 1f
        val i = index.coerceIn(0, (maxChildren - 1).coerceAtLeast(0))
        return AnimationTiming.reveal(animationElapsed(startNanos), riseMs, i * beatMs)
    }
    fun offset(index: Int): Float = 8f * (1f - alpha(index))
}
