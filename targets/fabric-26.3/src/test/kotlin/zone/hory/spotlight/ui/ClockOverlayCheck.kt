package zone.hory.spotlight.ui

import net.minecraft.client.gui.Hud
import net.minecraft.client.gui.screens.ChatScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.TitleScreen
import org.joml.Matrix3x2f
import zone.hory.spotlight.core.ClockPreferences
import zone.hory.spotlight.core.TimingTools
import zone.hory.spotlight.platform.ClockTools
import zone.hory.spotlight.platform.InventoryIndexClient

/** JDK 25, noGPU: actual ClockTools.render; no screen extraction or timing tick. */
object ClockOverlayCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(Runtime.version().feature() == 25) { "Run with JDK 25" }
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
            .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup()).forEach { it.apply() }
        fun field(name: String) = ClockTools::class.java.getDeclaredField(name).apply { isAccessible = true }
        val preferencesField = field("preferences")
        val originalPreferences = preferencesField.get(null)
        @Suppress("UNCHECKED_CAST")
        val clocks = field("clocks").get(null) as MutableMap<TimingTools.Mode, TimingTools>
        val originalClocks = clocks.toMap()
        @Suppress("UNCHECKED_CAST")
        val hidden = field("hidden").get(null) as MutableSet<TimingTools.Mode>
        val originalHidden = hidden.toSet()
        var reads = 0
        var now = 0L
        val sessions = TimingTools.Mode.entries.associateWith { mode ->
            TimingTools(mode, { reads++; now }, 10 * TimingTools.NANOS_PER_SECOND).apply { start() }
        }
        val baseline = sessions.mapValues { it.value.peek() }
        now = 60 * TimingTools.NANOS_PER_SECOND // Rendering must not finish these overdue clocks.
        var passed = 0
        val failures = mutableListOf<String>()
        fun scenario(name: String, body: () -> Unit) {
            try { body(); passed++; println("PASS noGPU $name") }
            catch (failure: Throwable) { failures += "$name: $failure"; failure.printStackTrace() }
        }
        try {
            clocks.clear(); clocks.putAll(sessions)
            hidden.clear()
            val prefs = ClockPreferences()
            preferencesField.set(null, prefs)
            InventoryIndexClient().use { fixture ->
                val client = fixture.client
                ContextHeadlessState.install(client)
                val hud = ContextHeadlessState.allocate(Hud::class.java)
                ContextHeadlessState.put(client.gui, "hud", hud)
                fun size(windowWidth: Int, windowHeight: Int, guiWidth: Int, guiHeight: Int) {
                    ContextHeadlessState.put(client.window, "width", windowWidth)
                    ContextHeadlessState.put(client.window, "height", windowHeight)
                    ContextHeadlessState.put(client.window, "guiScaledWidth", guiWidth)
                    ContextHeadlessState.put(client.window, "guiScaledHeight", guiHeight)
                }
                fun render(menus: Boolean = false): ClockOverlayGraphics {
                    val before = reads
                    val settings = ClockTools.settings()
                    val graphics = ClockOverlayGraphics.create()
                    val pose = Matrix3x2f(graphics.pose())
                    ClockTools.render(graphics, menus)
                    check(Matrix3x2f(graphics.pose()) == pose) { "Pose leaked" }
                    check(reads == before) { "Renderer observed time" }
                    check(sessions.mapValues { it.value.peek() } == baseline) { "Renderer mutated clocks" }
                    check(ClockTools.settings() == settings) { "Renderer mutated preferences" }
                    check((client.gui.screen() != null) == menus || (graphics.texts.isEmpty() && graphics.fills.isEmpty())) { "Wrong render pass drew clocks" }
                    return graphics
                }
                size(1600, 960, 800, 480)
                scenario("two stacked clocks") {
                    val g = render()
                    check(g.texts.size == 2 && g.fills.size == 2)
                    check(g.texts.map { it.value().substringBefore("  ") } == listOf("stopwatch", "timer"))
                    check(g.texts.map { it.y() } == listOf(8f, 21f))
                }
                scenario("finished results hidden immediately; sessions retained") {
                    hidden.addAll(listOf(TimingTools.Mode.STOPWATCH, TimingTools.Mode.TIMER))
                    try {
                        val g = render()
                        check(g.texts.isEmpty() && g.fills.isEmpty())
                        check(clocks.size == 2)
                    } finally { hidden.clear() }
                }
                scenario("hideGUI suppression") {
                    ContextHeadlessState.put(hud, "isHidden", true)
                    try { val g = render(); check(g.texts.isEmpty() && g.fills.isEmpty()) }
                    finally { ContextHeadlessState.put(hud, "isHidden", false) }
                }
                scenario("menu pass suppressed during gameplay") {
                    val g = render(menus = true)
                    check(g.texts.isEmpty() && g.fills.isEmpty())
                }
                for (screenType in listOf(SpotlightScreen::class.java, ChatScreen::class.java, TitleScreen::class.java)) scenario("${screenType.simpleName}: clocks visible only in menu pass, even with hideGUI") {
                    val visible = render()
                    // Sentinels avoid screen.init/extractRenderState and their GPU dependencies.
                    val screen = ContextHeadlessState.allocate(screenType) as Screen
                    val player = client.player
                    val level = client.level
                    ContextHeadlessState.put(client.gui, "current", screen)
                    if (screen is TitleScreen) { client.player = null; client.level = null }
                    try {
                        val hudPass = render()
                        check(hudPass.texts.isEmpty() && hudPass.fills.isEmpty())
                        val menuPass = render(menus = true)
                        check(menuPass.texts == visible.texts && menuPass.fills == visible.fills)
                        ContextHeadlessState.put(hud, "isHidden", true)
                        check(render(menus = true).texts == visible.texts)
                        hidden.add(TimingTools.Mode.STOPWATCH)
                        check(render(menus = true).texts.size == 1)
                        hidden.clear()
                        prefs.visible = false
                        val invisible = render(menus = true)
                        check(invisible.texts.isEmpty() && invisible.fills.isEmpty())
                        check(clocks.all { (mode, clock) -> clock === sessions[mode] })
                    } finally {
                        ContextHeadlessState.put(client.gui, "current", null)
                        ContextHeadlessState.put(hud, "isHidden", false)
                        client.player = player; client.level = level
                        hidden.clear(); prefs.visible = true
                    }
                }
                scenario("world transition and main menu retain clock overlay without reading time") {
                    val visible = render()
                    val player = client.player
                    val level = client.level
                    try {
                        client.level = ContextHeadlessState.allocate(ContextHeadlessState.TestLevel::class.java)
                        check(render().texts == visible.texts)
                        client.player = null; client.level = null
                        ContextHeadlessState.put(client.gui, "current", ContextHeadlessState.allocate(TitleScreen::class.java))
                        check(render(menus = true).texts == visible.texts)
                        ContextHeadlessState.put(client.gui, "current", null)
                        client.player = player; client.level = level
                        check(render().texts == visible.texts)
                        check(clocks.all { (mode, clock) -> clock === sessions[mode] })
                    } finally {
                        ContextHeadlessState.put(client.gui, "current", null)
                        client.player = player; client.level = level
                    }
                }
                scenario("visibility changes drawing, not timing") {
                    val visible = render().texts.toList()
                    prefs.visible = false
                    try { val g = render(); check(g.texts.isEmpty() && g.fills.isEmpty()) }
                    finally { prefs.visible = true }
                    check(render().texts == visible)
                }
                for ((ww, wh, gw, gh) in listOf(listOf(1600, 960, 800, 480), listOf(1920, 1080, 640, 360), listOf(320, 240, 160, 120))) {
                    for (scale in listOf(50, 100, 200)) for (anchor in listOf("top_left", "top_right", "bottom_left", "bottom_right")) {
                        for (offset in listOf(8, 4096)) scenario("${ww}x$wh GUI ${gw}x$gh $scale% $anchor offset=$offset") {
                            size(ww, wh, gw, gh)
                            prefs.scale = scale; prefs.anchor = anchor; prefs.x = offset; prefs.y = offset
                            val g = render()
                            check(g.texts.size == 2 && g.fills.size == 2)
                            val s = scale / 100f
                            val width = (gw / s).toInt()
                            val height = (gh / s).toInt()
                            val fullLines = listOf("stopwatch  00:00.00  running", "timer  00:10.00  running")
                            val boxWidth = minOf(width, fullLines.maxOf { client.font.width(it) } + 8)
                            val x = (if (anchor.endsWith("right")) width - boxWidth - offset else offset).coerceIn(0, width - boxWidth)
                            val y = (if (anchor.startsWith("bottom")) height - 26 + 2 - offset else offset).coerceIn(2, maxOf(2, height - 26 + 2))
                            g.texts.forEachIndexed { i, text ->
                                check(text.x() == (x + 4) * s && text.y() == (y + i * 13) * s) { "Wrong transformed text: $text" }
                                check(text.value() == client.font.plainSubstrByWidth(fullLines[i], maxOf(0, boxWidth - 8)))
                                val fill = g.fills[i]
                                check(fill == ClockOverlayGraphics.Fill(x * s, (y + i * 13 - 2) * s, (x + boxWidth) * s, (y + i * 13 + 11) * s))
                                check(fill.left() >= 0 && fill.right() <= gw && fill.top() >= 0 && fill.bottom() <= gh)
                                if (i > 0) check(g.fills[i - 1].bottom() == fill.top()) { "Stack overlap/gap" }
                            }
                        }
                    }
                }
            }
        } finally {
            clocks.clear(); clocks.putAll(originalClocks)
            hidden.clear(); hidden.addAll(originalHidden)
            preferencesField.set(null, originalPreferences)
        }
        println("ClockOverlayCheck noGPU: $passed passed, ${failures.size} failed; native draw boundaries only, no GPU/shader validation")
        check(failures.isEmpty()) { failures.joinToString("\n") }
    }
}
