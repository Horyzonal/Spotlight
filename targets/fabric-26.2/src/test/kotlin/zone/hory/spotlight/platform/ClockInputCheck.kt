package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import com.mojang.blaze3d.platform.Window
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Hud
import net.minecraft.client.gui.components.ChatComponent
import net.minecraft.client.gui.screens.ChatScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.network.chat.Component
import sun.misc.Unsafe
import zone.hory.spotlight.core.TimingTools
import zone.hory.spotlight.mixin.ClockKeyProbe
import zone.hory.spotlight.ui.HeadlessInputClient

/** Standalone native-input check; run scripts/dev clockInputCheck with JDK 25. */
object ClockInputCheck {
    private class TestGui(client: Minecraft, hud: Hud, state: net.minecraft.client.renderer.state.gui.GuiRenderState) : net.minecraft.client.gui.Gui(client, hud, state) {
        override fun setScreen(screen: Screen?) {
            javaClass.superclass.getDeclaredField("screen").apply { isAccessible = true }.set(this, screen)
        }
    }

    private class TestChat(client: Minecraft) : ChatComponent(client) {
        var messages = mutableListOf<Component>()
        override fun addClientSystemMessage(message: Component) { messages += message }
    }

    @JvmStatic fun main(args: Array<String>) {
        check(Runtime.version().feature() == 25) { "Run with JDK 25 explicitly" }
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        fun field(type: Class<*>, name: String) = generateSequence(type) { it.superclass }
                    .mapNotNull { runCatching { it.getDeclaredField(name) }.getOrNull() }.first().apply { isAccessible = true }
        val configDirectory = java.nio.file.Files.createTempDirectory("spotlight-clock-input").toRealPath()
        val loader = net.fabricmc.loader.api.FabricLoader.getInstance()
        val configField = field(loader.javaClass, "configDir")
        val savedConfig = configField.get(loader)
        configField.set(loader, configDirectory)
        val owner = field(ClockTools::class.java, "owner")
        val suppress = field(ClockTools::class.java, "suppressUntilRelease")
        val scope = field(ClockTools::class.java, "scope")
        val clocksField = field(ClockTools::class.java, "clocks")
        val hiddenField = field(ClockTools::class.java, "hidden")
        val mappingField = field(SpotlightClient::class.java, "openKeyMapping")
        val previousMapping = mappingField.get(null)
        val failures = mutableListOf<String>()
        var passed = 0
        HeadlessInputClient().use {
            val client = Minecraft.getInstance()
            field(Minecraft::class.java, "gui").set(client, unsafe.allocateInstance(TestGui::class.java))
            val hud = unsafe.allocateInstance(Hud::class.java) as Hud
            val chat = (unsafe.allocateInstance(TestChat::class.java) as TestChat).apply { messages = mutableListOf() }
            field(Hud::class.java, "chat").set(hud, chat)
            field(client.gui.javaClass, "hud").set(client.gui, hud)
            var copied: String? = null
            field(Minecraft::class.java, "keyboardHandler").set(client, object : net.minecraft.client.KeyboardHandler(client) {
                override fun setClipboard(value: String) { copied = value }
            })
            val window = unsafe.allocateInstance(Window::class.java) as Window
            field(Window::class.java, "handle").setLong(window, 42L)
            field(Window::class.java, "focused").setBoolean(window, true)
            field(Minecraft::class.java, "window").set(client, window)
            val player = unsafe.allocateInstance(LocalPlayer::class.java) as LocalPlayer
            client.player = player
            val mapping = KeyMapping("key.spotlight.clock_input_check", InputConstants.Type.KEYSYM,
                InputConstants.KEY_GRAVE, KeyMapping.Category.MISC)
            mappingField.set(null, mapping)
            val nativeKey = InputConstants.Type.KEYSYM.getOrCreate(InputConstants.KEY_GRAVE)
            val probe = ClockKeyProbe()
            @Suppress("UNCHECKED_CAST")
            val clocks = clocksField.get(null) as MutableMap<TimingTools.Mode, TimingTools>
            @Suppress("UNCHECKED_CAST")
            val hidden = hiddenField.get(null) as MutableSet<TimingTools.Mode>
            val savedClocks = clocks.toMap()
            val savedHidden = hidden.toSet()
            val savedOwner = owner.get(null)
            val savedSuppress = suppress.getBoolean(null)
            val savedScope = scope.get(null)
            fun drain(): Int {
                var count = 0
                while (mapping.consumeClick()) count++
                return count
            }
            fun route(action: Int, handle: Long = 42L, key: Int = InputConstants.KEY_GRAVE, modifiers: Int = org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT): Boolean {
                val event = KeyEvent(key, 0, modifiers)
                check(event.hasShiftDown() == (modifiers and org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT != 0))
                val consumed = probe.route(handle, action, event)
                // Vanilla mapping updates happen only after the cancellable HEAD injection.
                if (!consumed && handle == 42L && key == InputConstants.KEY_GRAVE && client.gui.screen() == null) {
                    mapping.setDown(action != InputConstants.RELEASE)
                    if (action != InputConstants.RELEASE) KeyMapping.click(nativeKey)
                }
                return consumed
            }
            fun select(mode: TimingTools.Mode, held: Boolean = false, duration: Long = 25 * 60 * TimingTools.NANOS_PER_SECOND, nanoTime: () -> Long = { 0L }): TimingTools {
                val clock = TimingTools(mode, nanoTime, duration)
                clocks.clear()
                hidden.clear()
                copied = null
                chat.messages.clear()
                clocks[mode] = clock
                owner.set(null, clock)
                suppress.setBoolean(null, held)
                scope.set(null, null)
                mapping.setDown(held)
                drain()
                return clock
            }
            fun scenario(name: String, body: () -> Unit) {
                try {
                    body()
                    passed++
                    println("PASS $name")
                } catch (failure: Throwable) {
                    failures += "$name: $failure"
                    failure.printStackTrace()
                } finally {
                    ClockTools.cancel()
                    field(client.gui.javaClass, "screen").set(client.gui, null)
                    field(Window::class.java, "focused").setBoolean(window, true)
                    client.player = player
                    client.level = null
                    mapping.setDown(false)
                    suppress.setBoolean(null, false)
                    drain()
                }
            }
            try {
                scenario("clock settings, controls and real alarms are menu-safe; Minecraft alarms require a world") {
                    zone.hory.spotlight.commands.registerClocks()
                    val commands = Spotlight.commands
                    check(commands.isNotEmpty())
                    check(commands.single { it.id == "spotlight:alarm_minecraft" }.access.menuSafe == false)
                    check(commands.filter { it.id != "spotlight:alarm_minecraft" }.all { it.access.menuSafe })
                }
                scenario("stopwatch: Shift toggles persist; repeats never count; stop copies and hides") {
                    var now = 0L
                    val clock = select(TimingTools.Mode.STOPWATCH, nanoTime = { now })
                    check(!route(InputConstants.PRESS, 43L)) { "Foreign window captured" }
                    check(route(InputConstants.REPEAT))
                    check(clock.peek().status == TimingTools.Status.IDLE)
                    check(route(InputConstants.PRESS))
                    repeat(3) { check(route(InputConstants.REPEAT)) }
                    check(clock.peek().status == TimingTools.Status.RUNNING && clock.peek().captureRemaining == 0)
                    check(!mapping.isDown && drain() == 0) { "Start leaked into palette mapping" }
                    check(route(InputConstants.RELEASE))
                    now = 123 * TimingTools.NANOS_PER_SECOND / 100
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.PAUSED)
                    check(owner.get(null) === clock)
                    check(copied == "00:01.23") { "Stop copied $copied instead of elapsed only" }
                    check(chat.messages.single().string == "[Spotlight] Stopwatch: 00:01.23 · copied")
                    check(TimingTools.Mode.STOPWATCH in hidden && clocks[TimingTools.Mode.STOPWATCH] === clock)
                    ClockTools.control(TimingTools.Mode.STOPWATCH, "copy")
                    check(copied == "00:01.23")
                    repeat(3) { check(route(InputConstants.REPEAT, modifiers = 0)) }
                    check(drain() == 0) { "Stop/repeat leaked into palette mapping" }
                    check(route(InputConstants.RELEASE, modifiers = 0))
                    check(!route(InputConstants.PRESS, modifiers = 0))
                    check(drain() == 1) { "Plain key must open palette exactly once" }
                    check(!route(InputConstants.RELEASE, modifiers = 0))
                    now += TimingTools.NANOS_PER_SECOND
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.RUNNING && clock.peek().elapsedNanos == 0L)
                    check(TimingTools.Mode.STOPWATCH !in hidden && owner.get(null) === clock)
                }
                scenario("timer: opening release gated; Shift starts pauses resumes") {
                    var now = 0L
                    val clock = select(TimingTools.Mode.TIMER, held = true, nanoTime = { now })
                    KeyMapping.click(nativeKey)
                    check(route(InputConstants.REPEAT))
                    check(clock.peek().status == TimingTools.Status.IDLE)
                    check(route(InputConstants.RELEASE, modifiers = 0))
                    check(drain() == 0) { "Opening click was not cleared" }
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.RUNNING && owner.get(null) === clock)
                    repeat(3) { check(route(InputConstants.REPEAT)) }
                    check(drain() == 0)
                    check(route(InputConstants.RELEASE))
                    now = TimingTools.NANOS_PER_SECOND
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.PAUSED && clock.peek().elapsedNanos == now)
                    check(TimingTools.Mode.TIMER !in hidden && copied == null)
                    check(route(InputConstants.RELEASE))
                    now *= 2
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.RUNNING && clock.peek().elapsedNanos == TimingTools.NANOS_PER_SECOND)
                    check(owner.get(null) === clock)
                }
                for (modifiers in listOf(org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT, org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT or InputConstants.MOD_CONTROL)) scenario("GLFW Shift modifier $modifiers toggles") {
                    val clock = select(TimingTools.Mode.TIMER)
                    check(route(InputConstants.PRESS, modifiers = modifiers))
                    check(clock.peek().status == TimingTools.Status.RUNNING)
                }
                for (modifiers in listOf(0, InputConstants.MOD_CONTROL, InputConstants.MOD_ALT, InputConstants.MOD_SUPER)) scenario("non-Shift modifiers $modifiers stay vanilla") {
                    val clock = select(TimingTools.Mode.TIMER)
                    val before = clock.peek()
                    check(!route(InputConstants.PRESS, modifiers = modifiers))
                    check(drain() == 1)
                    check(!route(InputConstants.REPEAT, modifiers = modifiers))
                    check(!route(InputConstants.RELEASE, modifiers = modifiers))
                    check(clock.peek() == before && owner.get(null) === clock)
                }
                for (screen in listOf<Screen>(ChatScreen("", false), object : Screen(Component.literal("Clock menu check")) {}, unsafe.allocateInstance(TitleScreen::class.java) as TitleScreen)) scenario("${screen.javaClass.simpleName}: plain passthrough; Shift toggle; selection retained") {
                    val clock = select(TimingTools.Mode.TIMER)
                    field(client.gui.javaClass, "screen").set(client.gui, screen)
                    if (screen is TitleScreen) client.player = null
                    val before = clock.peek()
                    check(!route(InputConstants.PRESS, modifiers = 0))
                    check(!route(InputConstants.REPEAT, modifiers = 0))
                    check(!route(InputConstants.RELEASE, modifiers = 0))
                    check(clock.peek() == before && drain() == 0)
                    ClockTools.tick()
                    check(owner.get(null) === clock)
                    check(route(InputConstants.PRESS))
                    repeat(3) { check(route(InputConstants.REPEAT)) }
                    check(clock.peek().status == TimingTools.Status.RUNNING && drain() == 0)
                    check(route(InputConstants.RELEASE))
                    ClockTools.tick()
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.PAUSED && owner.get(null) === clock)
                    check(client.gui.screen() === screen)
                }
                scenario("focus loss ignores fresh Shift; selection and held repeat suppression retained") {
                    val clock = select(TimingTools.Mode.TIMER)
                    field(Window::class.java, "focused").setBoolean(window, false)
                    check(!route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.IDLE)
                    route(InputConstants.RELEASE)
                    drain()
                    ClockTools.tick()
                    check(owner.get(null) === clock)
                    field(Window::class.java, "focused").setBoolean(window, true)
                    check(route(InputConstants.PRESS))
                    field(Window::class.java, "focused").setBoolean(window, false)
                    ClockTools.tick()
                    check(route(InputConstants.REPEAT) && drain() == 0)
                    check(clock.peek().status == TimingTools.Status.RUNNING && owner.get(null) === clock)
                    check(route(InputConstants.RELEASE, modifiers = 0))
                    field(Window::class.java, "focused").setBoolean(window, true)
                    check(!route(InputConstants.PRESS, modifiers = 0))
                    check(drain() == 1)
                }
                scenario("world transition before tick and disconnect retain running clock and selection") {
                    val clock = select(TimingTools.Mode.TIMER)
                    scope.set(null, Any())
                    client.level = unsafe.allocateInstance(ClientLevel::class.java) as ClientLevel
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.RUNNING && owner.get(null) === clock)
                    check(route(InputConstants.RELEASE))
                    client.level = null
                    client.player = null
                    ClockTools.tick()
                    check(clocks[TimingTools.Mode.TIMER] === clock && owner.get(null) === clock)
                    check(clock.peek().status == TimingTools.Status.RUNNING)
                    check(!route(InputConstants.PRESS, modifiers = 0))
                    check(drain() == 1)
                    route(InputConstants.RELEASE, modifiers = 0)
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.PAUSED)
                }
                scenario("timer completion hides overlay; one toast; retained copy; Shift restarts") {
                    var now = 0L
                    val clock = select(TimingTools.Mode.TIMER, duration = 1L, nanoTime = { now })
                    clock.start()
                    val before = zone.hory.spotlight.ui.ToastManager.history().size
                    now = 1L
                    ClockTools.tick()
                    check(TimingTools.Mode.TIMER in hidden && owner.get(null) === clock)
                    check(clocks[TimingTools.Mode.TIMER] === clock)
                    check(zone.hory.spotlight.ui.ToastManager.history().size == before + 1)
                    check(chat.messages.single().string == "[Spotlight] Timer finished")
                    ClockTools.tick()
                    check(zone.hory.spotlight.ui.ToastManager.history().size == before + 1)
                    check(chat.messages.size == 1)
                    ClockTools.control(TimingTools.Mode.TIMER, "copy")
                    check(copied?.contains("00:00.00") == true)
                    check(route(InputConstants.PRESS))
                    check(clock.peek().status == TimingTools.Status.RUNNING && TimingTools.Mode.TIMER !in hidden)
                }
                scenario("cancel selection preserves run; held repeats cannot open palette; abandon invalidates editor") {
                    val clock = select(TimingTools.Mode.STOPWATCH)
                    check(route(InputConstants.PRESS))
                    ClockTools.cancel()
                    check(owner.get(null) == null && clock.peek().captureRemaining == 0)
                    check(clock.peek().status == TimingTools.Status.RUNNING)
                    repeat(3) { check(route(InputConstants.REPEAT, modifiers = 0)) }
                    check(drain() == 0)
                    check(route(InputConstants.RELEASE, modifiers = 0))
                    check(!route(InputConstants.PRESS))
                    check(drain() == 1)
                    route(InputConstants.RELEASE)
                    val token = ClockTools.sessionToken(TimingTools.Mode.STOPWATCH)
                    ClockTools.abandonAll()
                    check(clocks.isEmpty() && hidden.isEmpty())
                    check(runCatching { ClockTools.arm(TimingTools.Mode.STOPWATCH, expectedSession = token) }.isFailure)
                }
                scenario("per-clock cancel removes session and closes menu; held repeat remains suppressed") {
                    select(TimingTools.Mode.TIMER)
                    check(route(InputConstants.PRESS))
                    field(client.gui.javaClass, "screen").set(client.gui, object : Screen(Component.literal("Clock cancel check")) {})
                    ClockTools.control(TimingTools.Mode.TIMER, "cancel")
                    check(clocks[TimingTools.Mode.TIMER] == null && owner.get(null) == null)
                    check(client.gui.screen() == null)
                    check(route(InputConstants.REPEAT) && drain() == 0)
                    check(route(InputConstants.RELEASE))
                    check(!route(InputConstants.PRESS, modifiers = 0) && drain() == 1)
                }
                scenario("legacy world token ignored for initial selection and duration restart in main menu") {
                    val clock = select(TimingTools.Mode.TIMER)
                    client.player = null
                    scope.set(null, Any())
                    ClockTools.arm(TimingTools.Mode.TIMER, "1m", clock, Any())
                    val selected = clocks.getValue(TimingTools.Mode.TIMER)
                    check(selected !== clock && owner.get(null) === selected)
                    ClockTools.restart(TimingTools.Mode.TIMER, "2m", selected, Any())
                    check(clocks.getValue(TimingTools.Mode.TIMER) !== selected)
                    check(clocks.getValue(TimingTools.Mode.TIMER).peek().status == TimingTools.Status.RUNNING)
                }
                scenario("stale initial duration prompt preserves newer session") {
                    val clock = select(TimingTools.Mode.TIMER)
                    val stale = TimingTools(TimingTools.Mode.TIMER, { 0L })
                    val failure = runCatching { ClockTools.arm(TimingTools.Mode.TIMER, "1m", stale, client.level) }.exceptionOrNull()
                    check(failure is IllegalArgumentException)
                    check(clocks[TimingTools.Mode.TIMER] === clock && owner.get(null) === clock)
                    check(clock.peek().status == TimingTools.Status.IDLE)
                }
                scenario("paused clock is not replaced by a fresh arm") {
                    val clock = select(TimingTools.Mode.TIMER)
                    clock.start()
                    clock.pause()
                    val failure = runCatching { ClockTools.arm(TimingTools.Mode.TIMER, "1m", clock, client.level) }.exceptionOrNull()
                    check(failure is IllegalArgumentException)
                    check(clocks[TimingTools.Mode.TIMER] === clock)
                    check(clock.peek().status == TimingTools.Status.PAUSED)
                }
                scenario("stale duration editor rejects replacing a session") {
                    val clock = select(TimingTools.Mode.TIMER)
                    val previous = TimingTools(TimingTools.Mode.TIMER, { 0L })
                    val failure = runCatching { ClockTools.restart(TimingTools.Mode.TIMER, "1m", previous, client.level) }.exceptionOrNull()
                    check(failure is IllegalArgumentException)
                    check(clocks[TimingTools.Mode.TIMER] === clock)
                    check(clock.peek().status == TimingTools.Status.IDLE)
                }
                scenario("screen opens before tick: held repeats suppressed; selection remains after close") {
                    val clock = select(TimingTools.Mode.STOPWATCH)
                    check(route(InputConstants.PRESS))
                    field(client.gui.javaClass, "screen").set(client.gui, ChatScreen("", false))
                    check(route(InputConstants.REPEAT, modifiers = 0))
                    ClockTools.tick()
                    check(owner.get(null) === clock && clock.peek().status == TimingTools.Status.RUNNING)
                    check(drain() == 0)
                    field(client.gui.javaClass, "screen").set(client.gui, null)
                    check(route(InputConstants.REPEAT, modifiers = 0) && drain() == 0)
                    check(route(InputConstants.RELEASE, modifiers = 0))
                    check(!route(InputConstants.PRESS, modifiers = 0) && drain() == 1)
                }
            } finally {
                clocks.clear(); clocks.putAll(savedClocks)
                hidden.clear(); hidden.addAll(savedHidden)
                owner.set(null, savedOwner)
                suppress.setBoolean(null, savedSuppress)
                scope.set(null, savedScope)
                mappingField.set(null, previousMapping)
                configField.set(loader, savedConfig)
                configDirectory.toFile().deleteRecursively()
            }
        }
        check(failures.isEmpty()) { "$passed passed; ${failures.size} failed:\n${failures.joinToString("\n")}" }
        println("Clock native input: $passed checks passed; no live client launched")
    }
}
