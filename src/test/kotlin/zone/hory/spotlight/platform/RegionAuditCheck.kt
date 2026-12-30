package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.input.KeyEvent
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import zone.hory.spotlight.ui.FillScreen
import zone.hory.spotlight.ui.RenderCompat
import zone.hory.spotlight.ui.ScreenSmokeCheck

/** Standalone native-widget/ray regression; no world, commands, window, or GPU. */
object RegionAuditCheck {
    @JvmStatic fun main(args: Array<String>) {
        ScreenSmokeCheck.fixture {
            net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup()).forEach { it.apply() }
            MacroTargetingCheck.run()
            RegionSelectionCheck.main(emptyArray())
            heightBoundaries()
            for (previous in listOf(false, true)) filterEdit(previous)
        }
        println("RegionAuditCheck passed: unresolved/stale filters, shortcuts, clear, height, reach, unloaded chunks")
    }

    private fun heightBoundaries() {
        fun trace(eyeY: Double, deltaY: Double, targetY: Int, missing: Boolean = false): MacroTargeting.Trace {
            val from = Vec3(0.5, eyeY, 0.5)
            val to = from.add(0.0, deltaY, 0.0)
            return MacroTargeting.trace(from, to, {
                check(it.y in -64..319) { "Out-of-height chunk queried" }
                !missing
            }, { it.y in -64..319 }) { pos ->
                if (pos.y != targetY) null else BlockHitResult(
                    AABB(pos).clip(from, to).orElseThrow(), Direction.UP, pos.immutable(), false)
            }
        }
        val above = trace(321.62, -256.0, 319)
        check(above.block == BlockPos(0, 319, 0))
        check(kotlin.math.abs(above.limitSqr - 1.62 * 1.62) < 1e-9)
        val below = trace(-66.5, 256.0, -64)
        check(below.block == BlockPos(0, -64, 0) && below.limitSqr == 2.5 * 2.5)
        check(trace(321.62, -256.0, 319, true).let { it.block == null && it.limitSqr > 0.0 && it.limitSqr < 4.0 })
        check(trace(-66.5, 256.0, -64, true).let { it.block == null && it.limitSqr == 2.5 * 2.5 })
        check(trace(576.5, -256.0, 319).block == null) // Beyond reach from the original eye.
        check(trace(-321.5, 256.0, -64).block == null)
        check(trace(321.62, 256.0, 319).block == null) // Never enters build height.
        check(trace(-66.5, -256.0, -64).block == null)
    }

    private fun key(screen: FillScreen, modifiers: Int = 0) =
        screen.keyPressed(KeyEvent(InputConstants.KEY_RETURN, 0, modifiers, false))

    private fun filterEdit(previous: Boolean) {
        val screen = FillScreen(null, "minecraft:glass")
        fun field(name: String) = screen.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(screen)
        fun button(name: String) = field(name) as Button
        fun action(name: String) = screen.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(screen)
        fun target(filter: Boolean) = screen.javaClass.getDeclaredMethod("target", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(screen, filter)
        fun search() = field("search") as EditBox
        fun press(name: String) = button(name).onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0, false))
        RenderCompat.init(screen, 800, 480)
        target(true)
        if (previous) {
            search().value = "minecraft:stone"
            key(screen)
            check(field("replaceBlock") == "minecraft:stone")
            // An edit before the queued focus transfer must cancel it.
        }
        search().value = "zzzznomatchingblockzzzz"
        check((field("results") as List<*>).isEmpty())
        check(field("replaceBlock") == null)
        check(!button("startButton").active && button("anyBlockButton").active)
        check(!button("filterTargetButton").message.string.contains("Any block"))
        key(screen)
        screen.tick()
        check(screen.focused === search())
        for (modifier in listOf(2, 8, 64, 128, 1024, 2048)) {
            key(screen, modifier)
            check(screen.focused === search() && field("replaceBlock") == null)
        }
        action("start") // Direct activation must also fail before permission/world checks.
        check((field("error") as String).contains("matching replacement block"))
        target(false)
        check(!button("startButton").active)
        RenderCompat.init(screen, 800, 480)
        check(!button("startButton").active)
        press("anyBlockButton")
        check(button("startButton").active && !button("anyBlockButton").active)
        check(field("replaceBlock") == null)
        target(true)
        search().value = "minecraft:dirt"
        key(screen)
        screen.tick()
        check(screen.focused === button("startButton"))
        check(field("replaceBlock") == "minecraft:dirt" && button("startButton").active)
        screen.setFocused(search())
        search().value = "" // Empty text is an edit, not explicit Any block.
        check(field("replaceBlock") == null && !button("startButton").active)
        press("anyBlockButton")
        check(button("startButton").active && field("replaceBlock") == null)
    }
}
