package dev.spotlight.ui

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

internal val animationsEnabled: Boolean get() = dev.spotlight.platform.Spotlight.spotlightSettings?.animations != false

internal object Anim {
    fun easeOutCubic(t: Float): Float = 1f - (1f - t.coerceIn(0f, 1f)).pow(3)
    fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f; val c3 = c1 + 1f; val x = t.coerceIn(0f, 1f) - 1f
        return 1f + c3 * x.pow(3) + c1 * x.pow(2)
    }
    fun easeInOutSine(t: Float): Float = (-(cos(PI.toFloat() * t.coerceIn(0f, 1f)) - 1f) / 2f)
    fun easeInCubic(t: Float): Float = t.coerceIn(0f, 1f).pow(3)
    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
    fun lerpColor(a: Int, b: Int, t: Float): Int {
        val tt = t.coerceIn(0f, 1f)
        val ar = (a shr 16) and 0xFF; val ag = (a shr 8) and 0xFF; val ab = a and 0xFF; val aa = (a shr 24) and 0xFF
        val br = (b shr 16) and 0xFF; val bg = (b shr 8) and 0xFF; val bb = b and 0xFF; val ba = (b shr 24) and 0xFF
        return (lerp(aa.toFloat(), ba.toFloat(), tt).toInt() shl 24) or
               (lerp(ar.toFloat(), br.toFloat(), tt).toInt() shl 16) or
               (lerp(ag.toFloat(), bg.toFloat(), tt).toInt() shl 8) or
               lerp(ab.toFloat(), bb.toFloat(), tt).toInt()
    }
    fun now(): Float = (System.nanoTime() % 1_000_000_000_000L) / 1_000_000f
}

internal class AnimFloat(private val durationMs: Float = 200f, private val easing: (Float) -> Float = Anim::easeOutCubic) {
    private var startMs = 0L
    private var from = 0f
    private var to = 0f
    var value = 0f; private set
    val active get() = System.currentTimeMillis() - startMs < durationMs
    fun snap(target: Float) { from = target; to = target; value = target; startMs = 0L }
    fun animate(target: Float) {
        if (!animationsEnabled) { snap(target); return }
        if (target == to && active) return
        from = value; to = target; startMs = System.currentTimeMillis()
    }
    fun tick() {
        if (startMs == 0L) { value = to; return }
        val t = ((System.currentTimeMillis() - startMs) / durationMs).coerceIn(0f, 1f)
        value = Anim.lerp(from, to, easing(t))
    }
}

internal class ScreenEntrance {
    private val fade = AnimFloat(180f)
    private val slide = AnimFloat(220f, Anim::easeOutBack)
    var alpha = 0f; private set
    var offsetY = 0f; private set
    init { fade.snap(0f); slide.snap(12f); fade.animate(1f); slide.animate(0f) }
    fun tick() { fade.tick(); slide.tick(); alpha = fade.value; offsetY = slide.value }
    fun applyColor(argb: Int): Int = Anim.lerpColor(argb and 0x00FFFFFF, argb, alpha)
}

internal class CurtainEntrance(
    private val dropMs: Float = 500f,
    private val wireMs: Float = 600f,
    private val staggerDelayMs: Float = 250f,
    private val rowRiseMs: Float = 220f,
    private val rowGapMs: Float = 50f,
) {
    private val startMs = System.currentTimeMillis()
    var curtain = 0f; private set
    var wire = 0f; private set
    var contentAlpha = 0f; private set
    fun rowAlpha(index: Int): Float {
        if (!animationsEnabled) return 1f
        val elapsed = System.currentTimeMillis() - startMs - staggerDelayMs - index * rowGapMs
        if (elapsed < 0) return 0f
        return Anim.easeOutCubic((elapsed / rowRiseMs).coerceIn(0f, 1f))
    }
    fun rowOffset(index: Int): Float {
        if (!animationsEnabled) return 0f
        val elapsed = System.currentTimeMillis() - startMs - staggerDelayMs - index * rowGapMs
        if (elapsed < 0) return 6f
        return Anim.lerp(6f, 0f, Anim.easeOutCubic((elapsed / rowRiseMs).coerceIn(0f, 1f)))
    }
    fun tick() {
        if (!animationsEnabled) { curtain = 1f; wire = 1f; contentAlpha = 1f; return }
        val elapsed = (System.currentTimeMillis() - startMs).toFloat()
        curtain = Anim.easeOutCubic((elapsed / dropMs).coerceIn(0f, 1f))
        wire = Anim.easeOutCubic((elapsed / wireMs).coerceIn(0f, 1f))
        contentAlpha = Anim.easeOutCubic(((elapsed - staggerDelayMs) / 200f).coerceIn(0f, 1f))
    }
    val done get() = !animationsEnabled || System.currentTimeMillis() - startMs > (dropMs + staggerDelayMs + 200f).toLong()
}

internal class CurtainExit(private val durationMs: Float = 350f) {
    private val startMs = System.currentTimeMillis()
    var curtain = 1f; private set
    var wire = 1f; private set
    var contentAlpha = 1f; private set
    val done get() = !animationsEnabled || System.currentTimeMillis() - startMs > durationMs.toLong()
    fun tick() {
        if (!animationsEnabled) { contentAlpha = 0f; curtain = 0f; wire = 0f; return }
        val elapsed = (System.currentTimeMillis() - startMs).toFloat()
        val t = (elapsed / durationMs).coerceIn(0f, 1f)
        contentAlpha = 1f - Anim.easeInCubic((t / 0.3f).coerceIn(0f, 1f))
        curtain = 1f - Anim.easeInOutSine(((t - 0.1f) / 0.6f).coerceIn(0f, 1f))
        wire = 1f - Anim.easeOutCubic(((t - 0.6f) / 0.4f).coerceIn(0f, 1f))
    }
}

internal class StaggerReveal(private val riseMs: Float = 300f, private val beatMs: Float = 28f, private val maxChildren: Int = 16) {
    private val startMs = System.currentTimeMillis()
    fun alpha(index: Int): Float {
        if (!animationsEnabled) return 1f
        val i = index.coerceAtMost(maxChildren - 1)
        val elapsed = System.currentTimeMillis() - startMs - i * beatMs
        if (elapsed < 0) return 0f
        return Anim.easeOutCubic((elapsed / riseMs).coerceIn(0f, 1f))
    }
    fun offset(index: Int): Float {
        if (!animationsEnabled) return 0f
        val i = index.coerceAtMost(maxChildren - 1)
        val elapsed = System.currentTimeMillis() - startMs - i * beatMs
        if (elapsed < 0) return 8f
        return Anim.lerp(8f, 0f, Anim.easeOutCubic((elapsed / riseMs).coerceIn(0f, 1f)))
    }
}
