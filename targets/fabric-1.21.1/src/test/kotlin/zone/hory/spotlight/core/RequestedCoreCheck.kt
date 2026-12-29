package zone.hory.spotlight.core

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
            hotkeySettingsAndMatcher(directory)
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

    private fun hotkeySettingsAndMatcher(directory: Path) {
        // 1. HotkeySettings encoding/decoding round-trip and strict validation
        val custom = HotkeySettings(
            context = HotkeyContext.ANY,
            activateOn = HotkeyAction.BOTH,
            allowExtraKeys = false,
            orderSensitive = true,
            exclusive = true,
            cancel = true,
        )
        check(HotkeySettings.fromEncoded(custom.context.ordinal, custom.activateOn.ordinal, custom.toFlags()) == custom)
        check(HotkeySettings.DEFAULT.isDefault && !custom.isDefault)
        rejects { HotkeySettings.fromEncoded(99, 0, 0) }
        rejects { HotkeySettings.fromEncoded(0, 99, 0) }
        rejects { HotkeySettings.fromEncoded(0, 0, 16) }

        // 2. CommandSettings backwards-compatible persistence (v1 default / v2 with custom options)
        val v1Path = directory.resolve("commands-v1.bin")
        val s1 = CommandSettings(v1Path)
        s1.setHotkey("cmd:a", "CTRL+K")
        java.io.DataInputStream(java.io.ByteArrayInputStream(Files.readAllBytes(v1Path))).use {
            check(it.readUTF() == "spotlight.commands.1") { "Default settings should keep v1 format" }
        }
        val v2Path = directory.resolve("commands-v2.bin")
        val s2 = CommandSettings(v2Path)
        s2.setHotkey("cmd:a", "CTRL+K", custom)
        s2.setHotkey("cmd:b", "F6")
        java.io.DataInputStream(java.io.ByteArrayInputStream(Files.readAllBytes(v2Path))).use {
            check(it.readUTF() == "spotlight.commands.2") { "Custom settings should use v2 format" }
        }
        val reloaded = CommandSettings(v2Path)
        check(reloaded.hotkeys == mapOf("cmd:a" to "CTRL+K", "cmd:b" to "F6"))
        check(reloaded.hotkeySettings("cmd:a") == custom)
        check(reloaded.hotkeySettings("cmd:b") == HotkeySettings.DEFAULT)
        // Rebinding preserves options; clearing removes them
        reloaded.setHotkey("cmd:a", "CTRL+J")
        check(reloaded.hotkeySettings("cmd:a") == custom)
        reloaded.setHotkey("cmd:a", "")
        check(reloaded.hotkeySettings("cmd:a") == HotkeySettings.DEFAULT)
        check(CommandSettings(v2Path).hotkeySettings("cmd:a") == HotkeySettings.DEFAULT)
        rejects { reloaded.setHotkeySettings("cmd:missing", custom) }

        // 3. HotkeyMatcher: allowExtraKeys (e.g., walking with W while triggering CTRL+K)
        val walkFriendly = HotkeyMatcher.Binding("walk", listOf("CTRL", "K"), HotkeySettings(allowExtraKeys = true))
        val strict = HotkeyMatcher.Binding("strict", listOf("CTRL", "K"), HotkeySettings(allowExtraKeys = false))
        check(HotkeyMatcher.isSatisfied(walkFriendly, setOf("CTRL", "K", "W"), listOf("W", "CTRL", "K")))
        check(!HotkeyMatcher.isSatisfied(strict, setOf("CTRL", "K", "W"), listOf("W", "CTRL", "K")))
        check(HotkeyMatcher.isSatisfied(strict, setOf("CTRL", "K"), listOf("CTRL", "K")))

        // 4. HotkeyMatcher: orderSensitive
        val ordered = HotkeyMatcher.Binding("ord", listOf("CTRL", "SHIFT", "G"), HotkeySettings(orderSensitive = true))
        check(HotkeyMatcher.isSatisfied(ordered, setOf("CTRL", "SHIFT", "G"), listOf("CTRL", "SHIFT", "G")))
        check(!HotkeyMatcher.isSatisfied(ordered, setOf("CTRL", "SHIFT", "G"), listOf("G", "CTRL", "SHIFT")))
        check(!HotkeyMatcher.isSatisfied(ordered, setOf("CTRL", "SHIFT", "G"), listOf("SHIFT", "CTRL", "G")))

        // 5. HotkeyMatcher: context & activateOn (PRESS / RELEASE / BOTH)
        val releaseGui = HotkeyMatcher.Binding(
            "rel",
            listOf("CTRL", "M"),
            HotkeySettings(context = HotkeyContext.GUI, activateOn = HotkeyAction.RELEASE, cancel = true),
        )
        val (t1, m1) = HotkeyMatcher.evaluate(listOf(releaseGui), setOf("CTRL", "M"), listOf("CTRL", "M"), emptySet(), inGui = true, contextAllowed = true)
        check(t1.isEmpty() && m1 == setOf("rel"))
        val (t2, m2) = HotkeyMatcher.evaluate(listOf(releaseGui), emptySet(), emptyList(), m1, inGui = true, contextAllowed = true)
        check(t2 == listOf(HotkeyMatcher.Trigger("rel", cancel = true)) && m2.isEmpty())
        val (tWrongCtx, _) = HotkeyMatcher.evaluate(listOf(releaseGui), emptySet(), emptyList(), m1, inGui = false, contextAllowed = true)
        check(tWrongCtx.isEmpty())

        val both = HotkeyMatcher.Binding("both", listOf("F7"), HotkeySettings(activateOn = HotkeyAction.BOTH))
        val (bp, bm) = HotkeyMatcher.evaluate(listOf(both), setOf("F7"), listOf("F7"), emptySet(), inGui = false, contextAllowed = true)
        val (br, bm2) = HotkeyMatcher.evaluate(listOf(both), emptySet(), emptyList(), bm, inGui = false, contextAllowed = true)
        check(bp.single().id == "both" && br.single().id == "both" && bm2.isEmpty())

        // 6. HotkeyMatcher: exclusive suppresses subset/non-exclusive bindings on same tick
        val base = HotkeyMatcher.Binding("base", listOf("K"), HotkeySettings(allowExtraKeys = true, exclusive = false))
        val combo = HotkeyMatcher.Binding("combo", listOf("CTRL", "K"), HotkeySettings(exclusive = true, cancel = true))
        val (exTriggers, _) = HotkeyMatcher.evaluate(
            listOf(base, combo), setOf("CTRL", "K"), listOf("CTRL", "K"), emptySet(), inGui = false, contextAllowed = true,
        )
        check(exTriggers == listOf(HotkeyMatcher.Trigger("combo", cancel = true)))
    }

    private fun hotkeyCapture() {
        val codes = zone.hory.spotlight.ui.HotkeyCapture.codes
        fun chord(code: Int, bits: Int, mac: Boolean = false) = zone.hory.spotlight.ui.HotkeyCapture.chord(code, bits, mac)
        val lShift = org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT
        val rShift = org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT
        val lCtrl = org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL
        val rCtrl = org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL
        val lAlt = org.lwjgl.glfw.GLFW.GLFW_MOD_ALT
        val rAlt = org.lwjgl.glfw.GLFW.GLFW_MOD_ALT
        val lGui = org.lwjgl.glfw.GLFW.GLFW_MOD_SUPER
        val rGui = org.lwjgl.glfw.GLFW.GLFW_MOD_SUPER
        val numLock = org.lwjgl.glfw.GLFW.GLFW_MOD_NUM_LOCK
        val capsLock = org.lwjgl.glfw.GLFW.GLFW_MOD_CAPS_LOCK
        check(chord(codes.getValue("G"), lCtrl) == "CTRL+G")
        check(chord(codes.getValue("G"), rCtrl or numLock) == "CTRL+G")
        check(chord(codes.getValue("G"), rShift) == "SHIFT+G")
        check(chord(codes.getValue("G"), lShift or lCtrl) == "CTRL+SHIFT+G")
        check(chord(codes.getValue("G"), lAlt) == "ALT+G")
        check(chord(codes.getValue("G"), rAlt) == "ALT+G")
        check(chord(codes.getValue("G"), lGui, mac = true) == "CTRL+G")
        check(chord(codes.getValue("G"), rGui, mac = true) == "CTRL+G")
        check(chord(codes.getValue("G"), lGui, mac = false) == "SUPER+G")
        check(chord(codes.getValue("G"), rGui, mac = false) == "SUPER+G")
        check(chord(codes.getValue("F5"), 0) == "F5")
        check(chord(codes.getValue("F5"), numLock or capsLock) == "F5")
        check(zone.hory.spotlight.ui.HotkeyCapture.hasNoModifiers(0))
        check(zone.hory.spotlight.ui.HotkeyCapture.hasNoModifiers(numLock or capsLock))
        check(!zone.hory.spotlight.ui.HotkeyCapture.hasNoModifiers(lCtrl))
        check(!zone.hory.spotlight.ui.HotkeyCapture.hasNoModifiers(rShift))
        check(zone.hory.spotlight.ui.HotkeyCapture.modifierBit(codes.getValue("LCONTROL")) == lCtrl)
        check(zone.hory.spotlight.ui.HotkeyCapture.modifierBit(codes.getValue("RSHIFT")) == rShift)
        check(zone.hory.spotlight.ui.HotkeyCapture.modifierBit(codes.getValue("LALT")) == lAlt)
        check(zone.hory.spotlight.ui.HotkeyCapture.modifierBit(codes.getValue("RWIN")) == rGui)
        check(chord(codes.getValue("RETURN"), 0) == "ENTER")
        check(chord(codes.getValue("NUMPAD5"), 0) == "KP_5")
        check(chord(-999, 0) == null)
        check(zone.hory.spotlight.ui.HotkeyCapture.modifierCodes.contains(codes.getValue("LSHIFT")))
        check(!zone.hory.spotlight.ui.HotkeyCapture.modifierCodes.contains(codes.getValue("G")))
        for (chord in listOf("CTRL+G", "CTRL+SHIFT+G", "ALT+G", "SHIFT+G", "SUPER+G", "F5", "ENTER", "KP_5")) {
            check(runCatching { CommandSettings.normalizeChord(chord) }.isSuccess) { "Capture chord rejected: $chord" }
        }
    }

    private fun animations() {
        val a = zone.hory.spotlight.ui.Anim
        check(a.easeOutCubic(0f) == 0f && a.easeOutCubic(1f) == 1f)
        check(a.easeOutBack(1f) == 1f)
        check(a.lerp(0f, 10f, 0.5f) == 5f)
        check(a.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f) == 0xFF7F7F7F.toInt())
        check(a.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0f) == 0xFF000000.toInt())
        check(a.lerpColor(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 1f) == 0xFFFFFFFF.toInt())
        val f = zone.hory.spotlight.ui.AnimFloat(100f)
        f.snap(0f); f.animate(1f)
        check(f.active)
        Thread.sleep(150)
        f.tick()
        check(!f.active && f.value == 1f)
        check(a.easeInCubic(0f) == 0f && a.easeInCubic(1f) == 1f)
        val curtain = zone.hory.spotlight.ui.CurtainEntrance(dropMs = 50f, wireMs = 60f, staggerDelayMs = 20f, rowRiseMs = 30f, rowGapMs = 10f)
        check(curtain.rowAlpha(0) == 0f && curtain.rowOffset(0) == 6f)
        Thread.sleep(300)
        curtain.tick()
        check(curtain.curtain == 1f && curtain.wire == 1f && curtain.done)
        check(curtain.rowAlpha(0) == 1f && curtain.rowAlpha(3) == 1f && curtain.rowOffset(3) == 0f)
        val exit = zone.hory.spotlight.ui.CurtainExit(50f)
        check(!exit.done && exit.contentAlpha == 1f)
        Thread.sleep(80)
        exit.tick()
        check(exit.done && exit.curtain == 0f && exit.wire == 0f && exit.contentAlpha == 0f)
        val stagger = zone.hory.spotlight.ui.StaggerReveal(riseMs = 30f, beatMs = 10f)
        check(stagger.alpha(5) == 0f)
        Thread.sleep(120)
        check(stagger.alpha(0) == 1f && stagger.alpha(5) == 1f && stagger.offset(5) == 0f)
        val toast = zone.hory.spotlight.ui.SpotlightToast("Spotlight", "test", durationMs = 60L)
        check(toast.alpha >= 0f && !toast.expired)
        Thread.sleep(80)
        check(toast.expired)
        zone.hory.spotlight.ui.ToastManager.show("Spotlight", "headless toast")
    }

    private fun toasts() {
        val duration = 4000L
        val now = System.currentTimeMillis()
        for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val age = (duration * fraction).toLong()
            val toast = zone.hory.spotlight.ui.SpotlightToast("t", "m", createdMs = now - age, durationMs = duration)
            val progress = 1f - (toast.age.toFloat() / toast.durationMs).coerceIn(0f, 1f)
            check(kotlin.math.abs(progress - (1f - fraction)) < 0.02f) { "Toast bar $progress != remaining ${1f - fraction}" }
        }
        var drawnWhileEmpty = 0L
        var emptyWhileDrawn = 0L
        for (age in 0..duration + 200 step 10) {
            val toast = zone.hory.spotlight.ui.SpotlightToast("t", "m", createdMs = now - age, durationMs = duration)
            val progress = 1f - (age.toFloat() / duration).coerceIn(0f, 1f)
            val drawn = !toast.expired && toast.alpha > 0f
            if (drawn && progress <= 0f) drawnWhileEmpty++
            if (!drawn && progress > 0.001f && age in 1 until duration) emptyWhileDrawn++
        }
        check(drawnWhileEmpty == 0L) { "Toast drawn $drawnWhileEmpty samples after bar empty" }
        check(emptyWhileDrawn == 0L) { "Toast hidden $emptyWhileDrawn samples while bar non-empty" }
        check(!zone.hory.spotlight.ui.SpotlightToast("t", "m", createdMs = now, durationMs = duration).expired)
        check(zone.hory.spotlight.ui.SpotlightToast("t", "m", createdMs = now - duration - 1, durationMs = duration).expired)
    }

    private fun slashSpaces() {
        check(zone.hory.spotlight.platform.collapseCommandSpaces("give @s  stone   64") == "give @s stone 64")
        check(zone.hory.spotlight.platform.collapseCommandSpaces("say \"a  b\"  c") == "say \"a  b\" c")
        check(zone.hory.spotlight.platform.collapseCommandSpaces("say 'x  y'   z") == "say 'x  y' z")
        check(zone.hory.spotlight.platform.collapseCommandSpaces("already single") == "already single")
    }

    private fun spotlightSettings(directory: Path) {
        val path = directory.resolve("spotlight.properties")
        val settings = zone.hory.spotlight.core.SpotlightSettings(path)
        check(settings.animations && !settings.replaceCommandKey)
        settings.setAnimations(false)
        check(!settings.animations)
        check(!zone.hory.spotlight.core.SpotlightSettings(path).animations)
        settings.setAnimations(true)
        check(zone.hory.spotlight.core.SpotlightSettings(path).animations)
        val previous = zone.hory.spotlight.platform.Spotlight.spotlightSettings
        zone.hory.spotlight.platform.Spotlight.spotlightSettings = settings
        try {
            settings.setAnimationSpeed(50)
            check(zone.hory.spotlight.ui.animationSpeed == 0.5f)
            settings.setAnimationSpeed(200)
            check(zone.hory.spotlight.ui.animationSpeed == 2f)
            settings.setAnimationSpeed(100)
            settings.setAnimations(false)
            check(!zone.hory.spotlight.ui.animationsEnabled)
            val curtain = zone.hory.spotlight.ui.CurtainEntrance()
            curtain.tick()
            check(curtain.done && curtain.contentAlpha == 1f && curtain.rowAlpha(3) == 1f && curtain.rowOffset(3) == 0f)
            check(zone.hory.spotlight.ui.CurtainExit().done)
            val stagger = zone.hory.spotlight.ui.StaggerReveal()
            check(stagger.alpha(5) == 1f && stagger.offset(5) == 0f)
            val toast = zone.hory.spotlight.ui.SpotlightToast("t", "m")
            check(toast.alpha == 1f && toast.slideX == 0f)
            settings.setAnimations(true)
            check(zone.hory.spotlight.ui.animationsEnabled)
        } finally {
            zone.hory.spotlight.platform.Spotlight.spotlightSettings = previous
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
