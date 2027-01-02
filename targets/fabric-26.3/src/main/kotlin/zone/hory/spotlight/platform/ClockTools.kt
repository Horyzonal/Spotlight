package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.input.KeyEvent
import zone.hory.spotlight.core.TimingTools
import zone.hory.spotlight.ui.SpotlightTheme
import zone.hory.spotlight.ui.themeText

/** Session-only clocks. Native key events own capture; ticks never synthesize presses. */
object ClockTools {
    private val clocks = linkedMapOf<TimingTools.Mode, TimingTools>()
    private var owner: TimingTools? = null
    private var suppressUntilRelease = false
    private var scope: Any? = null
    private var captureStarted = 0L
    private val hidden = mutableSetOf<TimingTools.Mode>()
    private val preferencesPath get() = net.fabricmc.loader.api.FabricLoader.getInstance().configDir.resolve("spotlight/clocks.properties")
    private var preferences = runCatching { zone.hory.spotlight.core.ClockPreferences.load(preferencesPath) }.getOrElse {
        org.slf4j.LoggerFactory.getLogger("spotlight").warn("Clock preferences invalid; original preserved", it)
        zone.hory.spotlight.core.ClockPreferences()
    }
    fun settings() = preferences.copy()
    fun configure(edit: (zone.hory.spotlight.core.ClockPreferences) -> Unit) {
        val next = preferences.copy().also(edit)
        next.save(preferencesPath)
        preferences = next
    }

    fun arm(mode: TimingTools.Mode, duration: String = "25m", expectedSession: Any? = clocks[mode], expectedWorld: Any? = Minecraft.getInstance().level) {
        val client = Minecraft.getInstance()
        require(clocks[mode] === expectedSession) { "Clock session or world changed; reopen clock command" }
        val nanos = requireNotNull(TimingTools.parseDuration(duration)) { "Use a positive duration such as 10m, 90s or 1h 30m" }
        val previousStatus = clocks[mode]?.snapshot()?.status
        require(previousStatus != TimingTools.Status.RUNNING && previousStatus != TimingTools.Status.PAUSED) {
            "Resume, restart or cancel the existing ${mode.name.lowercase()} first"
        }
        cancel()
        scope = client.level
        val clock = TimingTools(mode, System::nanoTime, nanos)
        clocks[mode] = clock
        owner = clock
        hidden.remove(mode)
        captureStarted = System.nanoTime()
        suppressUntilRelease = SpotlightClient.isOpenKeyDown()
        client.gui.setScreen(null)
        notifySpotlight(if (mode == TimingTools.Mode.STOPWATCH) "Stopwatch selected · Shift+Spotlight starts/stops" else "Timer selected · Shift+Spotlight starts/pauses")
    }

    fun cancel() {
        owner?.cancelCapture()
        owner = null
        // A captured physical press still owns repeats until its release.
    }

    fun abandonAll() {
        cancel()
        clocks.values.forEach { it.reset() }
        clocks.clear()
        hidden.clear()
    }

    fun control(mode: TimingTools.Mode, action: String) {
        val clock = requireNotNull(clocks[mode]) { "No ${mode.name.lowercase()} session" }
        if (action !in listOf("copy", "cancel")) owner = clock
        when (action) {
            "reset" -> { clock.reset(); hidden.remove(mode) }
            "restart" -> { clock.start(); hidden.remove(mode) }
            "pause" -> clock.pause()
            "resume" -> { clock.resume(); hidden.remove(mode) }
            "copy" -> SpotlightClipboard.copy(if (mode == TimingTools.Mode.STOPWATCH) formattedTime(clock.snapshot().elapsedNanos) else clockLine(mode, clock.snapshot()))
            "cancel" -> { if (owner === clock) cancel(); clock.reset(); clocks.remove(mode); hidden.remove(mode); Minecraft.getInstance().gui.setScreen(null) }
            else -> error("Unknown clock action")
        }
    }

    /** Explicit duration edit starts a fresh run; settings alone never replace a session. */
    fun sessionToken(mode: TimingTools.Mode): Any? = clocks[mode]
    fun worldToken(): Any? = Minecraft.getInstance().level

    fun restart(mode: TimingTools.Mode, duration: String, expectedSession: Any? = clocks[mode], expectedWorld: Any? = Minecraft.getInstance().level) {
        val client = Minecraft.getInstance()
        require(clocks[mode] === expectedSession) { "Clock session or world changed; reopen duration editor" }
        require(mode != TimingTools.Mode.STOPWATCH) { "Stopwatch has no duration" }
        requireNotNull(TimingTools.parseDuration(duration)) { "Use a positive duration such as 10m, 90s or 1h 30m" }
        val previous = requireNotNull(clocks[mode]) { "No ${mode.name.lowercase()} session" }
        val clock = TimingTools(mode, System::nanoTime,
            requireNotNull(TimingTools.parseDuration(duration)))
        if (owner === previous) cancel()
        previous.reset()
        clocks[mode] = clock
        hidden.remove(mode)
        clock.start()
    }

    /** Shift+Spotlight controls the selected local clock in gameplay, chat and menus. */
    @JvmStatic fun key(event: KeyEvent, action: Int): Boolean {
        if (!SpotlightClient.matchesOpenKey(event)) return false
        if (action == InputConstants.RELEASE) {
            val consumed = suppressUntilRelease
            suppressUntilRelease = false
            if (consumed) clearOpenKey()
            return consumed
        }
        if (suppressUntilRelease) return true
        if (!event.hasShiftDown()) return false
        val clock = owner ?: return false
        val client = Minecraft.getInstance()
        if (!client.isWindowActive) return false
        if (action != InputConstants.PRESS) return true
        clearOpenKey()
        suppressUntilRelease = true
        when (clock.snapshot().status) {
            TimingTools.Status.IDLE, TimingTools.Status.COMPLETE -> {
                clock.start()
                hidden.remove(clock.mode)
            }
            TimingTools.Status.RUNNING -> {
                clock.pause()
                if (clock.mode == TimingTools.Mode.STOPWATCH) {
                    hidden.add(clock.mode)
                    val value = formattedTime(clock.peek().elapsedNanos)
                    SpotlightClipboard.copy(value)
                    announce("Stopwatch: $value · copied")
                }
            }
            TimingTools.Status.PAUSED -> {
                if (clock.mode == TimingTools.Mode.STOPWATCH && clock.mode in hidden) clock.start() else clock.resume()
                hidden.remove(clock.mode)
            }
        }
        return true
    }

    private fun announce(message: String) {
        val client = Minecraft.getInstance()
        notifySpotlight(message)
        if (client.player != null) client.gui.hud.chat.addClientSystemMessage(net.minecraft.network.chat.Component.literal("[Spotlight] $message"))
    }

    fun tick() {
        AlarmTools.tick()
        QuickTools.tick()
        clocks.values.forEach { clock ->
            clock.drainNotifications().forEach { event ->
                if (event.mode == TimingTools.Mode.TIMER) hidden.add(event.mode)
                announce("Timer finished")
            }
        }
    }

    private fun clearOpenKey() = SpotlightClient.releaseOpenKey()

    private fun clockLine(mode: TimingTools.Mode, s: TimingTools.Snapshot): String {
        val name = mode.name.lowercase()
        val nanos = s.remainingNanos ?: s.elapsedNanos
        val status = if (s.captureRemaining > 0 && s.status == TimingTools.Status.IDLE) "selected" else if (s.status == TimingTools.Status.IDLE) "selected · Shift+Spotlight starts" else s.status.name.lowercase()
        return "$name  ${formattedTime(nanos)}  $status"
    }

    private fun formattedTime(nanos: Long): String {
        val seconds = nanos / TimingTools.NANOS_PER_SECOND
        return "%02d:%02d.%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60, nanos / 10_000_000 % 100)
    }

    fun render(graphics: GuiGraphicsExtractor, menus: Boolean = false) {
        val client = Minecraft.getInstance()
        if ((client.gui.screen() != null) != menus || (!menus && client.gui.hud.isHidden)) return
        val lines = (if (preferences.visible) clocks.filterKeys { it !in hidden }.map { (mode, clock) -> clockLine(mode, clock.peek()) } else emptyList()) + (if (menus) emptyList() else ContextTools.hudLines() + QuickTools.hudLines())
        if (lines.isEmpty()) return
        val scale = preferences.scale / 100f
        val width = (client.window.guiScaledWidth / scale).toInt().coerceAtLeast(1)
        val height = (client.window.guiScaledHeight / scale).toInt().coerceAtLeast(1)
        val layout = zone.hory.spotlight.core.ClockOverlayLayout.fit(width, height,
            lines.maxOf { client.font.width(it) } + 8, lines.size, preferences.anchor, preferences.x, preferences.y)
        if (layout.rows == 0) return
        val boxWidth = layout.width
        val x = layout.x
        val top = layout.top
        graphics.pose().pushMatrix()
        try {
            graphics.pose().scale(scale, scale)
            lines.take(layout.rows).forEachIndexed { i, line ->
                val y = top + i * 13
                graphics.fill(x, y - 2, x + boxWidth, y + 11, SpotlightTheme.color(0xCC101722))
                graphics.themeText(client.font, client.font.plainSubstrByWidth(line, (boxWidth - 8).coerceAtLeast(0)), x + 4, y, SpotlightTheme.color(0xFFF2F5FC))
            }
        } finally { graphics.pose().popMatrix() }
    }
}
