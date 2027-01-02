package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants.*
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.input.KeyEvent
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import zone.hory.spotlight.mixin.ClockKeyProbe
import zone.hory.spotlight.mixin.ContextInputProbe
import zone.hory.spotlight.platform.ContextTools
import zone.hory.spotlight.platform.InventoryIndexClient

/** JDK 25 main; existing native headless fixture, no renderer or transformed mixin dispatch. */
object ContextToolsHeadlessCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(Runtime.version().feature() == 21) { "Run with JDK 25" }
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        var passed = 0
        val failures = mutableListOf<String>()
        fun scenario(name: String, body: () -> Unit) {
            try { body(); passed++; println("PASS $name") }
            catch (failure: Throwable) { failures += "$name: $failure"; failure.printStackTrace(); println("FAIL ${failures.last()}") }
        }
        InventoryIndexClient(ContextHeadlessState.TestClient::class.java).use { fixture ->
            val client = fixture.client
            val loader = net.fabricmc.loader.api.FabricLoader.getInstance()
            ContextHeadlessState.put(loader, "configDir", java.nio.file.Files.createTempDirectory("spotlight-context-input").toRealPath())
            var copied = ""
            var copies = 0
            ContextHeadlessState.put(client, "keyboardHandler", object : net.minecraft.client.KeyboardHandler(client) {
                override fun setClipboard(value: String) { copied = value; copies++ }
            })
            val dynamic = net.minecraft.data.registries.VanillaRegistries.createLookup()
            val builtIn = fixture.level.registryAccess()
            val registries = java.lang.reflect.Proxy.newProxyInstance(
                net.minecraft.core.RegistryAccess.Frozen::class.java.classLoader,
                arrayOf(net.minecraft.core.RegistryAccess.Frozen::class.java)
            ) { _, method, args ->
                val lookup = net.minecraft.core.HolderLookup.Provider::class.java.methods.firstOrNull {
                    it.name == method.name && it.parameterCount == method.parameterCount
                }
                if (lookup != null) lookup.invoke(dynamic, *(args ?: emptyArray()))
                else method.invoke(builtIn, *(args ?: emptyArray()))
            } as net.minecraft.core.RegistryAccess.Frozen
            ContextHeadlessState.put(fixture.connection, "registryAccess", registries)
            ContextHeadlessState.put(fixture.level, "registryAccess", registries)
            val inventoryPlayer = fixture.player
            ContextHeadlessState.linkEquipment(inventoryPlayer)
            ContextHeadlessState.install(client)
            val player = client.player as ContextHeadlessState.TestPlayer
            val level = client.level as ContextHeadlessState.TestLevel
            val keys = ClockKeyProbe()
            val probe = ContextInputProbe()
            fun key(key: Int, action: Int, window: Long = 42L) = keys.route(window, action, KeyEvent(key, 0, 0))
            fun hit(x: Int) { client.hitResult = BlockHitResult(Vec3(x + 0.5, 64.5, 0.5), Direction.UP, BlockPos(x, 64, 0), false) }
            fun start() {
                client.setScreen(null)
                client.setWindowActive(true)
                player.dead = false
                ContextTools.startMeasurement()
            }
            fun points() = ContextTools.hudLines().single { it.startsWith("A:") }
            fun completed(a: Int, b: Int) {
                check(!ContextTools.active())
                check(ContextTools.hudLines().isEmpty())
                check(client.screen == null)
                check(ContextTools.resultUnavailable() == null)
                check(copied == (listOf("A: $a 64 0 | B: $b 64 0") +
                    zone.hory.spotlight.platform.ContextMeasurement.between(
                        zone.hory.spotlight.platform.ContextPoint(a, 64, 0),
                        zone.hory.spotlight.platform.ContextPoint(b, 64, 0)).lines()).joinToString("\n"))
                check(ToastManager.history().first().message == "Measurement copied")
            }
            scenario("keyboard selection, repeat/release, Escape cancellation via callback") {
                start(); hit(1)
                val previousCopies = copies
                check(!key(KEY_RETURN, PRESS, 43L))
                check(key(KEY_RETURN, PRESS)); check(points() == "A: 1 64 0 | B: unset")
                hit(2); check(key(KEY_RETURN, REPEAT)); check(points().endsWith("B: unset"))
                check(key(KEY_RETURN, RELEASE)); check(key(KEY_NUMPADENTER, PRESS))
                completed(1, 2)
                check(copies == previousCopies + 1)
                val completedCopies = copies
                check(key(KEY_NUMPADENTER, REPEAT)); check(key(KEY_NUMPADENTER, RELEASE))
                check(copies == completedCopies)
                check(!key(KEY_ESCAPE, PRESS)); check(!key(KEY_ESCAPE, RELEASE))
                ContextTools.changeA(); hit(0)
                check(points() == "A: 1 64 0 | B: 2 64 0")
                check(key(KEY_ESCAPE, PRESS)); check(!ContextTools.active())
                check(key(KEY_ESCAPE, REPEAT)); check(key(KEY_ESCAPE, RELEASE))
                check(ContextTools.resultUnavailable() == null)
            }
            scenario("mouse endpoints, repeats, attack/use/held attack callbacks") {
                start(); hit(3)
                check(!probe.mouse(43L, MOUSE_BUTTON_LEFT, PRESS))
                check(probe.mouse(42L, MOUSE_BUTTON_LEFT, PRESS))
                hit(4); check(probe.mouse(42L, MOUSE_BUTTON_LEFT, PRESS))
                check(points() == "A: 3 64 0 | B: unset")
                check(probe.mouse(42L, MOUSE_BUTTON_LEFT, RELEASE))
                check(probe.attack() && probe.use() && probe.heldAttack())
                check(probe.mouse(42L, MOUSE_BUTTON_RIGHT, PRESS))
                completed(3, 4)
                val completedCopies = copies
                check(probe.mouse(42L, MOUSE_BUTTON_RIGHT, PRESS))
                check(probe.mouse(42L, MOUSE_BUTTON_RIGHT, RELEASE))
                check(copies == completedCopies)
                check(!probe.attack() && !probe.use() && !probe.heldAttack())
            }
            scenario("mouse B before A completes only once both endpoints exist") {
                start(); hit(15)
                val previousCopies = copies
                check(probe.mouse(42L, MOUSE_BUTTON_RIGHT, PRESS))
                check(points() == "A: unset | B: 15 64 0")
                check(copies == previousCopies)
                check(probe.attack() && probe.use() && probe.heldAttack())
                check(probe.mouse(42L, MOUSE_BUTTON_RIGHT, RELEASE))
                hit(16); check(probe.mouse(42L, MOUSE_BUTTON_LEFT, PRESS))
                completed(16, 15)
                check(copies == previousCopies + 1)
                check(probe.mouse(42L, MOUSE_BUTTON_LEFT, RELEASE))
            }
            scenario("unloaded hit rejected; focus loss cancels; captured release swallowed") {
                start(); hit(5); level.loaded = false
                val previousCopies = copies
                check(key(KEY_RETURN, PRESS)); check(points() == "A: unset | B: unset")
                check(ContextTools.hudLines().last().contains("loaded block"))
                check(copies == previousCopies)
                level.loaded = true
                client.setWindowActive(false)
                check(!ContextTools.active())
                client.setWindowActive(true)
                check(!ContextTools.active()); check(key(KEY_RETURN, RELEASE))
            }
            scenario("lost release after focus loss permits fresh vanilla key edges") {
                for (captured in listOf(KEY_RETURN, KEY_NUMPADENTER, KEY_ESCAPE)) {
                    start(); hit(8); check(key(captured, PRESS))
                    client.setWindowActive(false)
                    check(!ContextTools.active())
                    client.setWindowActive(true)
                    check(key(captured, REPEAT))
                    check(!key(captured, PRESS))
                    check(!key(captured, REPEAT)); check(!key(captured, RELEASE))
                    check(!key(captured, PRESS)); check(!key(captured, RELEASE))
                }
            }
            scenario("fresh PRESS without release selects again; held REPEAT does not") {
                for (captured in listOf(KEY_RETURN, KEY_NUMPADENTER)) {
                    start(); hit(9); check(key(captured, PRESS))
                    hit(10); check(key(captured, REPEAT))
                    check(points() == "A: 9 64 0 | B: unset")
                    check(key(captured, PRESS))
                    completed(9, 10)
                    check(key(captured, RELEASE))
                }
                ContextTools.cancel()
            }
            scenario("retained result swaps, explicitly copies and changes either endpoint") {
                start(); hit(11); check(ContextTools.handleSelect()); hit(12); check(ContextTools.handleSelect())
                completed(11, 12)
                val completedCopies = copies
                ContextTools.swap()
                check(copies == completedCopies && !ContextTools.active())
                client.setScreen(ClockSettingsScreen(null))
                ContextTools.copy(); completed(12, 11)
                check(copies == completedCopies + 1)
                val stops = player.stops
                ContextTools.changeA()
                check(ContextTools.active() && player.stops > stops)
                check(points() == "A: 12 64 0 | B: 11 64 0")
                hit(13); check(ContextTools.handleSelect()); completed(13, 11)
                ContextTools.changeB()
                check(ContextTools.active())
                hit(14); check(ContextTools.handleSelect()); completed(13, 14)
                check(!ContextTools.handleSelect())
                check(copies == completedCopies + 3)
            }
            scenario("screen and death cancel; world identity invalidates results") {
                start(); client.setScreen(ClockSettingsScreen(null)); check(!ContextTools.active())
                start(); player.dead = true; check(!ContextTools.active()); player.dead = false
                start(); hit(6); check(ContextTools.handleSelect()); hit(7); check(ContextTools.handleSelect())
                check(ContextTools.resultUnavailable() == null)
                client.level = fixture.level
                check(!ContextTools.active()); check(ContextTools.resultUnavailable() != null)
                client.level = level
            }
            client.setWindowActive(true)
            // Comparison uses the fixture's real inventory, not the selection-only player double.
            client.player = inventoryPlayer; client.level = fixture.level
            inventoryPlayer.inventory.setItem(0, ItemStack(Items.STONE, 7))
            inventoryPlayer.inventory.setItem(1, ItemStack(Items.DIAMOND, 2))
            val before = (0 until inventoryPlayer.inventory.containerSize).map { inventoryPlayer.inventory.getItem(it).copy() }
            fun unchanged() = before.indices.forEach { check(ItemStack.matches(before[it], inventoryPlayer.inventory.getItem(it))) { "Inventory slot $it mutated" } }
            fun button(screen: net.minecraft.client.gui.screens.Screen, prefix: String) = screen.children().filterIsInstance<Button>().first { it.message.string.startsWith(prefix) }
            fun press(button: Button) { button.onPress(KeyEvent(KEY_RETURN, 0, 0)) }
            scenario("comparison snapshot selection/swap/differences never mutates inventory") {
                val comparison = ContextTools.comparison()
                check(comparison.isValid())
                check(comparison.candidates.first { it.source == "Inventory slot 1" }.stack !== inventoryPlayer.inventory.getItem(0))
                val screen = ContextToolsScreen(null, comparison)
                client.setScreen(screen)
                press(button(screen, "Diamond")); press(button(screen, "Swap")); press(button(screen, "Differences only"))
                check(screen.children().filterIsInstance<AbstractWidget>().none { it.message.string == "Shared facts" })
                unchanged()
                client.level = level
                check(!comparison.isValid())
                press(button(screen, "Swap"))
                unchanged()
                check(screen.children().filterIsInstance<AbstractWidget>().any { it.message.string.startsWith("Baseline: Diamond") })
            }
            scenario("comparison copy summary closes to gameplay, not parent picker or menu") {
                client.player = inventoryPlayer
                client.level = fixture.level
                val parent = ClockSettingsScreen(null)
                val comparison = ContextTools.comparison()
                val baseline = ContextTools.Candidate(comparison.baselineSource, comparison.held)
                val screen = ContextToolsScreen(parent, comparison)
                client.setScreen(screen)
                press(button(screen, "Diamond"))
                val previousCopies = copies
                press(button(screen, "Copy summary"))
                check(copies == previousCopies + 1)
                check(client.screen == null)
                check(copied.startsWith("Baseline: ${baseline.name} · ${baseline.id} · ${baseline.source}\nCompared: Diamond · minecraft:diamond · Inventory slot 2\n"))
                check(copied.contains("Shared facts\n") && copied.contains("Baseline only / different\n") &&
                    copied.contains("Compared only / different\n") && copied.contains("Count: 2"))
                baseline.facts.forEach { check(it in copied) }
                check(ToastManager.history().first().message == "Summary copied")
                unchanged()
            }
            scenario("comparison Back preserves picker query, source, page and focus") {
                client.player = inventoryPlayer
                client.level = fixture.level
                val screen = ContextToolsScreen(null, ContextTools.comparison())
                client.setScreen(screen)
                press(button(screen, "Search:"))
                val prompt = client.screen as PromptScreen
                val input = prompt.children().filterIsInstance<net.minecraft.client.gui.components.EditBox>().single()
                input.value = "diamond"
                prompt.keyPressed(KeyEvent(KEY_RETURN, 0, 0))
                check(client.screen === screen)
                press(button(screen, "Diamond"))
                press(button(screen, "Back to picker"))
                check(button(screen, "Search:").message.string.contains("diamond"))
                check((screen.focused as? Button)?.message?.string?.startsWith("Diamond") == true)
                unchanged()
            }
            scenario("comparison stale tick closes; stale build rejected; snapshots stay detached") {
                client.level = fixture.level
                val comparison = ContextTools.comparison()
                val screen = ContextToolsScreen(null, comparison)
                client.setScreen(screen)
                inventoryPlayer.inventory.getItem(0).count = 9
                check(comparison.candidates.first { it.source == "Inventory slot 1" }.stack.count == 7)
                inventoryPlayer.inventory.getItem(0).count = 7
                client.player = player
                check(!comparison.isValid())
                val stale = ContextToolsScreen(null, comparison)
                                stale.init(800, 480)
                                check(stale.children().filterIsInstance<Button>().map { it.message.string } == listOf("Close")) { "Stale comparison built actionable comparison controls" }
                screen.tick(); check(client.screen == null); unchanged()
                client.player = inventoryPlayer
            }
            scenario("clock invalid number stays in prompt; Escape returns invoking focus") {
                val screen = ClockSettingsScreen(null)
                client.setScreen(screen)
                val offset = button(screen, "X offset:")
                screen.focused = offset
                press(offset)
                val prompt = client.screen!!
                check(prompt is PromptScreen)
                val settings = zone.hory.spotlight.platform.ClockTools.settings()
                prompt.children().filterIsInstance<net.minecraft.client.gui.components.EditBox>().single().value = "2147483648"
                check(prompt.keyPressed(KeyEvent(KEY_RETURN, 0, 0)))
                check(client.screen === prompt)
                check(zone.hory.spotlight.platform.ClockTools.settings() == settings)
                check(prompt.keyPressed(KeyEvent(KEY_ESCAPE, 0, 0)))
                check(client.screen === screen)
                check((screen.focused as? AbstractWidget)?.message?.string?.startsWith("X offset:") == true)
            }
            ContextTools.cancel()
        }
        println("Context headless: $passed passed; ${failures.size} failed; no GPU validation")
        check(failures.isEmpty()) { failures.joinToString("\n") }
    }
}
