package zone.hory.spotlight.ui

import zone.hory.spotlight.core.AnimationTiming as Timing

/** Standalone: run with animation-check.py; also callable from the main test harness. */
internal object AnimationTimingCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(Timing.elapsed(10_000_000L, 5_000_000L) == 0f)
        check(Timing.elapsed(0L, 100_000_000L, 2f) == 200f)
        check(Timing.elapsed(0L, 100_000_000L, 0.5f) == 50f)
        check(Timing.progress(-1f, 0f) == 0f)
        check(Timing.progress(0f, 0f) == 1f)
        check(Timing.progress(100f, 50f, 100f) == 0f)
        check(Timing.progress(150f, 50f, 100f) == 1f)
        check(Timing.entranceDuration(140f, 200f, 0f) == 340f)
        check(Timing.entranceDuration(50f, 600f, 20f) == 600f)
        check(Timing.entranceDuration(50f, 60f, 250f) == 450f)
        check(Timing.contentDelay(50f, 20f) == 50f)
        check(Timing.rowAlpha(140f, 0, 140f, 0f, 120f, 16f) == 0f)
        check(Timing.rowAlpha(156f, 1, 140f, 0f, 120f, 16f) == 0f)
        check(Timing.rowAlpha(276f, 1, 140f, 0f, 120f, 16f) == 1f)
        for (curve in listOf<(Float) -> Float>(Timing::easeOutCubic, Timing::easeInCubic, Timing::easeInOutSine)) {
            check(curve(0f) == 0f && curve(1f) == 1f)
            var previous = 0f
            for (i in 0..1000) {
                val value = curve(i / 1000f)
                check(value in previous..1f)
                previous = value
            }
        }
        check(Anim.easeOutBack(1f) == 1f)
        check(Anim.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f) == 0xFF7F7F7F.toInt())
        check(Anim.lerpColor(0x00123456, 0xFFABCDEF.toInt(), 0f) == 0x00123456)
        check(Anim.lerpColor(0x00123456, 0xFFABCDEF.toInt(), 1f) == 0xFFABCDEF.toInt())
        check(Timing.exitContent(0f) == 1f && Timing.exitContent(0.3f) == 0f)
        check(Timing.exitCurtain(0f) == 1f && Timing.exitCurtain(1f) == 0f)
        check(Timing.exitWire(0f) == 1f && Timing.exitWire(1f) == 0f)

        val before = System.nanoTime()
        val screen = ScreenEntrance()
        screen.tick(before)
        check(screen.alpha == 0f && screen.offsetY == 12f)
        var previousAlpha = 0f
        var previousOffset = 12f
        val after = System.nanoTime()
        for (i in 0..500) {
            screen.tick(after + i * 1_000_000L)
            check(screen.alpha in previousAlpha..1f)
            check(screen.offsetY in 0f..previousOffset)
            previousAlpha = screen.alpha
            previousOffset = screen.offsetY
        }
        check(screen.alpha == 1f && screen.offsetY == 0f)

        val curtain = CurtainEntrance()
        curtain.tick(before)
        check(curtain.elapsed == 0f && curtain.contentAlpha == 0f && curtain.rowAlpha(0) == 0f)
        check(curtain.rowOffset(0) == 6f && !curtain.done)
        curtain.tick(System.nanoTime() + 1_000_000_000L)
        check(curtain.done && curtain.curtain == 1f && curtain.wire == 1f && curtain.contentAlpha == 1f)
        check(curtain.rowAlpha(3) == 1f && curtain.rowOffset(3) == 0f)
        val exit = CurtainExit()
        exit.tick(before)
        check(exit.contentAlpha == 1f && exit.curtain == 1f && exit.wire == 1f)
        exit.tick(System.nanoTime() + 1_000_000_000L)
        check(exit.contentAlpha == 0f && exit.curtain == 0f && exit.wire == 0f)
        val value = AnimFloat(100f)
        value.snap(0f)
        check(!value.active)
        value.animate(1f)
        check(value.active)
        value.tick(System.nanoTime() + 1_000_000_000L)
        check(value.value == 1f && !value.active)
        value.animate(1f)
        check(!value.active)
        val stagger = StaggerReveal()
        check(stagger.alpha(100) == 0f && stagger.offset(100) == 8f)
        check(stagger.alpha(-1) >= 0f)
        val previousSettings = zone.hory.spotlight.platform.Spotlight.spotlightSettings
        val settingsPath = java.nio.file.Files.createTempDirectory("animation-speed-check").resolve("settings.properties")
        try {
            zone.hory.spotlight.platform.Spotlight.spotlightSettings = zone.hory.spotlight.core.SpotlightSettings(settingsPath).apply { setAnimationSpeed(50) }
            check(animationSpeed == 0.5f)
            zone.hory.spotlight.platform.Spotlight.spotlightSettings!!.setAnimationSpeed(200)
            check(animationSpeed == 2f)
        } finally {
            zone.hory.spotlight.platform.Spotlight.spotlightSettings = previousSettings
            java.nio.file.Files.deleteIfExists(settingsPath)
            java.nio.file.Files.delete(settingsPath.parent)
        }
        println("AnimationTimingCheck passed")
    }
}
