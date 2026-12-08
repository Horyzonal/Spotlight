package dev.spotlight.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

object RequestedCoreCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        check(Calculator.evaluate("2 + 3 * (4 - 1)")?.value == 11.0)
        check(Calculator.evaluate("-2^2")?.value == -4.0)
        check(Calculator.evaluate("2^3^2")?.value == 512.0)
        check(Calculator.evaluate("1e2 / 4 + 5 % 2")?.value == 26.0)
        check(Calculator.evaluate("130")?.stacks == "2 stacks + 2")
        check(Calculator.evaluate("-65.5")?.stacks == "-1 stacks + -1.5")
        check(Calculator.evaluate("0.5")?.display == "0.5")
        for (invalid in listOf("", "hello", "1/0", "0%0", "2(3)", "NaN", "1e16", "9^999",
            "1 +", "(".repeat(65) + "1" + ")".repeat(65), "1".repeat(513))) {
            check(Calculator.evaluate(invalid) == null) { "Accepted calculator input: $invalid" }
        }
        val directory = Files.createTempDirectory("spotlight-core-check-")
        try {
            settings(directory)
            spotlightSettings(directory)
            hotkeyCapture()
            animations()
            toasts()
            slashSpaces()
            locations(directory)
            sync()
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
        println("RequestedCoreCheck passed: calculator, settings, hotkey capture, animations, locations, reconciliation")
    }

    private fun hotkeyCapture() {
        val codes = dev.spotlight.ui.HotkeyCapture.codes
        fun chord(code: Int, bits: Int, mac: Boolean = false) = dev.spotlight.ui.HotkeyCapture.chord(code, bits, mac)
        check(chord(codes.getValue("G"), 2) == "CTRL+G")
        check(chord(codes.getValue("G"), 1 or 2) == "CTRL+SHIFT+G")
        check(chord(codes.getValue("G"), 8, mac = true) == "CTRL+G")
        check(chord(codes.getValue("G"), 8, mac = false) == "SUPER+G")
        check(chord(codes.getValue("F5"), 0) == "F5")
        check(chord(codes.getValue("RETURN"), 0) == "ENTER")
        check(chord(codes.getValue("NUMPAD5"), 0) == "KP_5")
        check(chord(-999, 0) == null)
        check(dev.spotlight.ui.HotkeyCapture.modifierCodes.contains(codes.getValue("LSHIFT")))
        check(!dev.spotlight.ui.HotkeyCapture.modifierCodes.contains(codes.getValue("G")))
        for (chord in listOf("CTRL+G", "CTRL+SHIFT+G", "SUPER+G", "F5", "ENTER", "KP_5")) {
            check(runCatching { CommandSettings.normalizeChord(chord) }.isSuccess) { "Capture chord rejected: $chord" }
        }
    }

    private fun animations() {
        val a = dev.spotlight.ui.Anim
        check(a.easeOutCubic(0f) == 0f && a.easeOutCubic(1f) == 1f)
        check(a.easeOutBack(1f) == 1f)
        check(a.lerp(0f, 10f, 0.5f) == 5f)
        check(a.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f) == 0xFF7F7F7F.toInt())
        check(a.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0f) == 0xFF000000.toInt())
        check(a.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 1f) == 0xFFFFFFFF.toInt())
        val f = dev.spotlight.ui.AnimFloat(100f)
        f.snap(0f); f.animate(1f)
        check(f.active)
        Thread.sleep(150)
        f.tick()
        check(!f.active && f.value == 1f)
        check(a.easeInCubic(0f) == 0f && a.easeInCubic(1f) == 1f)
        val curtain = dev.spotlight.ui.CurtainEntrance(dropMs = 50f, wireMs = 60f, staggerDelayMs = 20f, rowRiseMs = 30f, rowGapMs = 10f)
        check(curtain.rowAlpha(0) == 0f && curtain.rowOffset(0) == 6f)
        Thread.sleep(300)
        curtain.tick()
        check(curtain.curtain == 1f && curtain.wire == 1f && curtain.done)
        check(curtain.rowAlpha(0) == 1f && curtain.rowAlpha(3) == 1f && curtain.rowOffset(3) == 0f)
        val exit = dev.spotlight.ui.CurtainExit(50f)
        check(!exit.done && exit.contentAlpha == 1f)
        Thread.sleep(80)
        exit.tick()
        check(exit.done && exit.curtain == 0f && exit.wire == 0f && exit.contentAlpha == 0f)
        val stagger = dev.spotlight.ui.StaggerReveal(riseMs = 30f, beatMs = 10f)
        check(stagger.alpha(5) == 0f)
        Thread.sleep(120)
        check(stagger.alpha(0) == 1f && stagger.alpha(5) == 1f && stagger.offset(5) == 0f)
        val toast = dev.spotlight.ui.SpotlightToast("Spotlight", "test", durationMs = 60L)
        check(toast.alpha >= 0f && !toast.expired)
        Thread.sleep(80)
        check(toast.expired)
        dev.spotlight.ui.ToastManager.show("Spotlight", "headless toast")
    }

    private fun toasts() {
        val duration = 4000L
        val now = System.currentTimeMillis()
        for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val age = (duration * fraction).toLong()
            val toast = dev.spotlight.ui.SpotlightToast("t", "m", createdMs = now - age, durationMs = duration)
            val progress = 1f - (toast.age.toFloat() / toast.durationMs).coerceIn(0f, 1f)
            check(kotlin.math.abs(progress - (1f - fraction)) < 0.02f) { "Toast bar $progress != remaining ${1f - fraction}" }
        }
        var drawnWhileEmpty = 0L
        var emptyWhileDrawn = 0L
        for (age in 0..duration + 200 step 10) {
            val toast = dev.spotlight.ui.SpotlightToast("t", "m", createdMs = now - age, durationMs = duration)
            val progress = 1f - (age.toFloat() / duration).coerceIn(0f, 1f)
            val drawn = !toast.expired && toast.alpha > 0f
            if (drawn && progress <= 0f) drawnWhileEmpty++
            if (!drawn && progress > 0.001f && age in 1 until duration) emptyWhileDrawn++
        }
        check(drawnWhileEmpty == 0L) { "Toast drawn $drawnWhileEmpty samples after bar empty" }
        check(emptyWhileDrawn == 0L) { "Toast hidden $emptyWhileDrawn samples while bar non-empty" }
        check(!dev.spotlight.ui.SpotlightToast("t", "m", createdMs = now, durationMs = duration).expired)
        check(dev.spotlight.ui.SpotlightToast("t", "m", createdMs = now - duration - 1, durationMs = duration).expired)
    }

    private fun slashSpaces() {
        check(dev.spotlight.platform.collapseCommandSpaces("give @s  stone   64") == "give @s stone 64")
        check(dev.spotlight.platform.collapseCommandSpaces("say \"a  b\"  c") == "say \"a  b\" c")
        check(dev.spotlight.platform.collapseCommandSpaces("say 'x  y'   z") == "say 'x  y' z")
        check(dev.spotlight.platform.collapseCommandSpaces("already single") == "already single")
    }

    private fun spotlightSettings(directory: Path) {
        val path = directory.resolve("spotlight.properties")
        val settings = dev.spotlight.core.SpotlightSettings(path)
        check(settings.animations && !settings.replaceCommandKey)
        settings.setAnimations(false)
        check(!settings.animations)
        check(!dev.spotlight.core.SpotlightSettings(path).animations)
        settings.setAnimations(true)
        check(dev.spotlight.core.SpotlightSettings(path).animations)
        val previous = dev.spotlight.platform.Spotlight.spotlightSettings
        dev.spotlight.platform.Spotlight.spotlightSettings = settings
        try {
            settings.setAnimations(false)
            check(!dev.spotlight.ui.animationsEnabled)
            val curtain = dev.spotlight.ui.CurtainEntrance()
            curtain.tick()
            check(curtain.done && curtain.contentAlpha == 1f && curtain.rowAlpha(3) == 1f && curtain.rowOffset(3) == 0f)
            check(dev.spotlight.ui.CurtainExit().done)
            val stagger = dev.spotlight.ui.StaggerReveal()
            check(stagger.alpha(5) == 1f && stagger.offset(5) == 0f)
            val toast = dev.spotlight.ui.SpotlightToast("t", "m")
            check(toast.alpha == 1f && toast.slideX == 0f)
            settings.setAnimations(true)
            check(dev.spotlight.ui.animationsEnabled)
        } finally {
            dev.spotlight.platform.Spotlight.spotlightSettings = previous
        }
    }

    private fun rejects(block: () -> Unit) {
        check(runCatching(block).isFailure) { "Expected validation or IO failure" }
    }

    private fun settings(directory: Path) {
        val path = directory.resolve("commands.bin")
        val settings = CommandSettings(path)
        settings.setAlias("give", " G ")
        settings.setHotkey("give", "shift+control+g")
        check(settings.aliases == mapOf("give" to "g"))
        check(settings.hotkeys == mapOf("give" to "CTRL+SHIFT+G"))
        check(settings.resolveAlias("G") == "give")
        check(settings.resolveAlias("g stone") == null)
        val bytes = Files.readAllBytes(path)
        rejects { settings.setAlias("other", "g") }
        rejects { settings.setHotkey("other", "G+SHIFT+CTRL") }
        rejects { settings.setAlias("bad\nid", "b") }
        rejects { settings.setAlias("other", "two words") }
        for (chord in listOf("CTRL", "CTRL+CTRL+G", "CTRL++G", "G+H", "F26", "FAKE")) {
            rejects { CommandSettings.normalizeChord(chord) }
        }
        check(Files.readAllBytes(path).contentEquals(bytes))
        val loaded = CommandSettings(path)
        check(loaded.aliases == settings.aliases && loaded.hotkeys == settings.hotkeys)
        loaded.setAlias("give", "")
        loaded.setHotkey("give", "")
        check(CommandSettings(path).aliases.isEmpty() && CommandSettings(path).hotkeys.isEmpty())
        val blocked = directory.resolve("blocked")
        Files.createDirectory(blocked)
        Files.writeString(blocked.resolve("keep"), "keep")
        val target = directory.resolve("failure.bin")
        val failed = CommandSettings(target)
        Files.createDirectory(target)
        Files.writeString(target.resolve("keep"), "keep")
        rejects { failed.setAlias("give", "g") }
        check(failed.aliases.isEmpty())
        check(Files.readString(target.resolve("keep")) == "keep")
        Files.write(path, byteArrayOf(0, 1, 2))
        rejects { CommandSettings(path) }
    }

    private fun locations(directory: Path) {
        val path = directory.resolve("locations.bin")
        val store = LocationStore(path)
        val home = SavedLocation("home", "Home", 1.5, 64.0, -3.0, "minecraft:overworld", "server:a")
        store.put(home)
        store.put(home.copy(scope = "server:b"))
        store.put(home.copy(name = "Updated", dimension = "minecraft:the_nether"))
        check(store.list("server:a").single().name == "Updated")
        check(store.list("server:b").single() == home.copy(scope = "server:b"))
        val bytes = Files.readAllBytes(path)
        rejects { store.put(home.copy(x = Double.NaN)) }
        rejects { store.put(home.copy(z = Double.POSITIVE_INFINITY)) }
        rejects { store.put(home.copy(id = "bad\nid")) }
        rejects { store.put(home.copy(name = "x".repeat(129))) }
        rejects { store.put(home.copy(scope = "")) }
        check(Files.readAllBytes(path).contentEquals(bytes))
        val loaded = LocationStore(path)
        check(loaded.list("server:a") == store.list("server:a"))
        loaded.remove("server:a", "home")
        check(LocationStore(path).list("server:a").isEmpty())
        check(LocationStore(path).list("server:b").size == 1)
        Files.write(path, bytes.copyOf(bytes.size - 1))
        rejects { LocationStore(path) }
    }

    private fun sync() {
        val home = SavedLocation("home", "Home", 0.0, 64.0, 0.0, "minecraft:overworld", "world:a")
        val changed = home.copy(x = 10.0)
        fun merge(base: List<SavedLocation>, local: List<SavedLocation>, remote: List<SavedLocation>) =
            LocationSync.reconcile(home.scope, base, local, remote)
        check(merge(emptyList(), listOf(home), emptyList()).merged == listOf(home))
        check(merge(listOf(home), listOf(home), listOf(changed)).merged == listOf(changed))
        check(merge(listOf(home), emptyList(), listOf(home)).merged!!.isEmpty())
        check(merge(listOf(home), listOf(changed), listOf(changed)).merged == listOf(changed))
        val conflict = merge(listOf(home), emptyList(), listOf(changed))
        check(conflict.merged == null && conflict.conflicts.single().id == "home")
        check(merge(emptyList(), listOf(home), listOf(changed)).merged == null)
        rejects { merge(emptyList(), listOf(home, home), emptyList()) }
        rejects { merge(emptyList(), listOf(home.copy(scope = "world:b")), emptyList()) }
        check(requirePlayerName("Notch") == "Notch")
        check(requirePlayerName("a_b_123") == "a_b_123")
        check(requirePlayerName("x".repeat(16)) == "x".repeat(16))
        rejects { requirePlayerName("") }
        rejects { requirePlayerName("x".repeat(17)) }
        rejects { requirePlayerName("a b") }
        rejects { requirePlayerName("a;say hi") }
        rejects { requirePlayerName("a\nb") }
        rejects { requirePlayerName("§x") }
    }
}
