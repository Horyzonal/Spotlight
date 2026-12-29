package zone.hory.spotlight.platform

import zone.hory.spotlight.core.SpotlightSettings
import zone.hory.spotlight.core.ThemeLibrary
import zone.hory.spotlight.ui.PaletteOptions
import zone.hory.spotlight.ui.SpotlightTheme
import java.nio.file.Files
import java.nio.file.Path


internal object ExtendedOptionsCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        check(parseExtendedFov("-2147483648") == Int.MIN_VALUE)
        check(parseExtendedFov("2147483647") == Int.MAX_VALUE)
        for (text in listOf("0", "-1", "29", "111")) check(parseExtendedFov(text) == text.toInt())
        for (text in listOf("", "2147483648", "-2147483649", "1.0", "1e2", "NaN", "Infinity", "1 2")) {
            check(runCatching { parseExtendedFov(text) }.isFailure) { "Accepted FOV: $text" }
        }
        for (text in listOf("-2147483648", "2147483647", "-0.25", "0", "1.5", "1e2", "2147483646.75")) {
            check(parseExtendedGamma(text) == text.toDouble())
        }
        for (text in listOf("", "NaN", "Infinity", "-Infinity", "1e309", "1.2.3", "0x1.0p0", "2147483648", "-2147483649", "2147483647.00000000001", "-2147483648.00000000001")) {
            check(runCatching { parseExtendedGamma(text) }.isFailure) { "Accepted gamma: $text" }
        }
        val directory = Files.createTempDirectory("spotlight-extended-check")
        val path = directory.resolve("options.properties")
        try {
            checkPaletteOptions(directory)
            val store = ExtendedOptionsStore(path)
            check(store.gamma == null && store.fov == null && !Files.exists(path))
            store.save(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE)
            val loaded = ExtendedOptionsStore(path)
            check(loaded.gamma == Int.MIN_VALUE.toDouble() && loaded.fov == Int.MAX_VALUE)
            loaded.save(1.25, Int.MIN_VALUE)
            check(ExtendedOptionsStore(path).gamma == 1.25)
            check(ExtendedOptionsStore(path).fov == Int.MIN_VALUE)
            val saved = Files.readAllBytes(path)
            check(runCatching { loaded.save(Double.NaN, 0) }.isFailure)
            check(Files.readAllBytes(path).contentEquals(saved))
            loaded.save(null, null)
            check(ExtendedOptionsStore(path).gamma == null && ExtendedOptionsStore(path).fov == null)
            Files.writeString(path, "gamma=NaN\nfov=70\n")
            check(runCatching { ExtendedOptionsStore(path) }.isFailure)
            check(Files.readString(path) == "gamma=NaN\nfov=70\n")
            val blocked = directory.resolve("blocked")
            Files.writeString(blocked, "keep")
            val failedStore = ExtendedOptionsStore(blocked.resolve("options.properties"))
            check(runCatching { failedStore.save(2.0, 120) }.isFailure)
            failedStore.previewGamma(0.5, 1)
            check(failedStore.effectiveGamma == 0.55)
            check(runCatching { failedStore.confirmPreview() }.isFailure)
            check(failedStore.effectiveGamma == null && failedStore.effectiveFov == null)
            check(failedStore.gamma == null && failedStore.fov == null)
            check(Files.readString(blocked) == "keep")
            println("Extended options checks passed: signed boundaries, decimals, invalid input, persistence, reset, write failure.")
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    private fun checkPaletteOptions(directory: Path) {
        val path = directory.resolve("preview.properties")
        val store = ExtendedOptionsStore(path)
        store.previewFov(70, 1)
        check(store.effectiveFov == 75 && store.fov == null && !Files.exists(path))
        store.cancelPreview()
        check(store.effectiveFov == null)
        check(runCatching { store.previewGamma(Double.NaN, 1) }.isFailure)
        store.save(0.5, Int.MAX_VALUE)
        val before = Files.readAllBytes(path)
        val library = ThemeLibrary(directory)
        val options = PaletteOptions(store) { library }
        val settingsPath = directory.resolve("settings.properties")
        val previous = Spotlight.spotlightSettings
        try {
            Spotlight.spotlightSettings = SpotlightSettings(settingsPath)
            check(!options.adjust("setting:hotkey", 1) && !options.adjust("setting:unknown", -1))
            check(!options.adjust("setting:grid", 0) && !options.adjust("setting:grid", 2))
            check(options.label("setting:grid") == "OFF" && !Files.exists(settingsPath))
            check(options.adjust("setting:grid", -1) && options.label("setting:grid") == "ON")
            check(SpotlightSettings(settingsPath).gridMode && options.previewId == null)
            check(options.adjust("setting:palette_size", 1) && options.label("setting:palette_size") == "105%")
            Spotlight.spotlightSettings!!.setAnimationSpeed(51)
            check(options.adjust("setting:animation_speed", -1) && SpotlightSettings(settingsPath).animationSpeed == 50)

            repeat(2) { check(options.adjust("spotlight:gamma", 1)) }
            check(options.previewId == "spotlight:gamma" && options.label("spotlight:gamma") == "0.6")
            check(store.gamma == 0.5 && store.effectiveGamma == 0.6)
            check(options.adjust("spotlight:fov", 1))
            check(store.effectiveGamma == 0.5 && store.effectiveFov == 110)
            check(Files.readAllBytes(path).contentEquals(before))
            options.cancel()
            check(options.previewId == null && store.effectiveFov == Int.MAX_VALUE)
            store.save(-5.0, Int.MIN_VALUE)
            check(options.adjust("spotlight:fov", -1) && store.effectiveFov == 30)
            options.confirm()
            check(ExtendedOptionsStore(path).fov == 30 && store.gamma == -5.0)
            check(options.adjust("spotlight:gamma", -1) && store.effectiveGamma == 0.0)
            repeat(21) { options.adjust("spotlight:gamma", 1) }
            options.confirm()
            check(ExtendedOptionsStore(path).gamma == 1.0 && store.fov == 30)

            val active = directory.resolve("spotlight-theme.properties")
            check(options.adjust("spotlight:themes", 1))
            check(options.previewId == "spotlight:themes" && !SpotlightTheme.isDefault())
            check(SpotlightTheme.open().config == library.load("bw").config && !Files.exists(active))
            options.cancel()
            check(SpotlightTheme.isDefault() && !Files.exists(active))
            check(options.adjust("spotlight:themes", 1))
            Files.createDirectory(active)
            options.confirm()
            check(options.previewId == null && SpotlightTheme.isDefault() && Files.isDirectory(active))
            Files.delete(active)
            check(options.adjust("spotlight:themes", 1))
            options.confirm()
            check(library.load("current").config == library.load("bw").config && !SpotlightTheme.isDefault())
            check(options.adjust("spotlight:themes", -1))
            options.confirm()
            check(SpotlightTheme.isDefault() && options.previewId == null)
        } finally {
            options.cancel()
            Spotlight.spotlightSettings = previous
        }
    }
}
