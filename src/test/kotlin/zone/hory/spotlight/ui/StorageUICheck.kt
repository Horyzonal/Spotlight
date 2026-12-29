package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.input.MouseButtonInfo
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

object StorageUICheck {
    @JvmStatic fun main(args: Array<String>) = HeadlessInputClient().use {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
            .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup()).forEach { it.apply() }
        check(net.minecraft.client.Minecraft.getInstance().lastInputType == net.minecraft.client.InputType.MOUSE)
        check(InputConstants.MOUSE_BUTTON_LEFT == 1)
        check(InputConstants.MOUSE_BUTTON_RIGHT == 3)
        fun mouse(button: Int, x: Double = 12.0, y: Double = 32.0) = MouseButtonEvent(x, y, MouseButtonInfo(button, 0))
        fun key(code: Int) = KeyEvent(code, code, 0, false)
        val chestRoutes = mapOf(
            InputConstants.KEY_F to ChestShortcut.SEARCH,
            InputConstants.KEY_S to ChestShortcut.SAVE_HELD,
            InputConstants.KEY_I to ChestShortcut.INVENTORY,
            InputConstants.KEY_N to ChestShortcut.NEW_COLLECTION,
            InputConstants.KEY_K to ChestShortcut.MORE,
        )
        for (editing in listOf(false, true)) for ((code, route) in chestRoutes) {
            check(chestShortcut(code, true, false, false, editing, true) == route)
            check(chestShortcut(code, false, false, false, editing, true) == null)
            check(chestShortcut(code, true, true, false, editing, true) == null)
            check(chestShortcut(code, true, false, true, editing, true) == null)
            check(chestShortcut(code, true, false, false, editing, false) == if (route == ChestShortcut.MORE) null else route)
            for (modifier in listOf(64, 128, 1024, 2048)) {
                val event = KeyEvent(code, code, modifier, false)
                check(chestShortcut(code, primaryModifier(event), event.hasShiftDown(), event.hasAltDown(), editing, true) ==
                    if (primaryModifier(event)) route else null)
            }
        }
        val textKeys = listOf(InputConstants.KEY_A, InputConstants.KEY_C, InputConstants.KEY_V, InputConstants.KEY_X,
            InputConstants.KEY_Z, InputConstants.KEY_Y, InputConstants.KEY_BACKSPACE, InputConstants.KEY_SPACE,
            InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT, InputConstants.KEY_HOME, InputConstants.KEY_END)
        for (primary in listOf(false, true)) for (shift in listOf(false, true)) for (alt in listOf(false, true)) {
            for (code in textKeys) for (editing in listOf(false, true)) {
                check(chestShortcut(code, primary, shift, alt, editing, true) == null)
            }
            for (editing in listOf(false, true)) for (selected in listOf(false, true)) {
                check(chestShortcut(InputConstants.KEY_DELETE, primary, shift, alt, editing, selected) ==
                    if (!primary && !shift && !alt && !editing && selected) ChestShortcut.REMOVE else null)
            }
        }
        val deathLocation = zone.hory.spotlight.core.SavedLocation("death", "Death", 1.5, 64.0, -2.0, "minecraft:overworld", "a".repeat(64))
        check(localTeleportCommand(deathLocation, "minecraft:overworld") == "/tp @s 1.5 64 -2")
        check(localTeleportCommand(deathLocation, "minecraft:the_nether") == "/execute in minecraft:overworld run tp @s 1.5 64 -2")
        check(runCatching { localTeleportCommand(deathLocation.copy(x = Double.NaN), "minecraft:overworld") }.isFailure)
        check(runCatching { localTeleportCommand(deathLocation.copy(dimension = "bad run op"), "minecraft:overworld") }.isFailure)
        val saved = listOf("1:4 Tools" to net.minecraft.nbt.CompoundTag().apply { putString("id", "minecraft:diamond_sword") },
            "2:8 Blocks" to net.minecraft.nbt.CompoundTag().apply { putString("id", "minecraft:stone") })
        fun name(raw: net.minecraft.nbt.CompoundTag) = if (raw.getStringOr("id", "").endsWith("sword")) "Diamond Sword" else "Stone"
        check(searchVaultItems("", saved, ::name) == saved)
        check(searchVaultItems("dmnd swrd", saved, ::name).single().first == "1:4 Tools")
        check(searchVaultItems("Blocks", saved, ::name).single().first == "2:8 Blocks")
        check(searchVaultItems("minecraft:stone", saved, ::name).single().second === saved[1].second)
        check(searchVaultItems("missing", saved, ::name).isEmpty())
        for (width in listOf(144, 288, 320, 426, 640, 720)) {
            val layout = TemplateGridLayout(width)
            check(layout.columns in 1..4)
            check(layout.contentHeight(0) == 0)
            for (count in listOf(1, 7, 54, 108)) {
                for (index in 0 until count) {
                    check(layout.x(index) >= 0)
                    check(layout.x(index) + layout.cellWidth - 6 <= width)
                    check(layout.y(index) + layout.cardHeight <= layout.contentHeight(count))
                }
                val rows = (count + layout.columns - 1) / layout.columns
                check(layout.contentHeight(count) == rows * layout.step - 6)
            }
        }
        val positions = (0..40).map(::inventoryCopyPosition)
        check(positions.toSet().size == 41)
        check(inventoryCopyPosition(9) == (0 to 18))
        check(inventoryCopyPosition(35) == (144 to 54))
        check(inventoryCopyPosition(0) == (0 to 76))
        check(inventoryCopyPosition(8) == (144 to 76))
        check(inventoryCopyPosition(36) == (0 to 114))
        check(inventoryCopyPosition(40) == (72 to 114))
        check(runCatching { inventoryCopyPosition(41) }.isFailure)
        var activations = 0
        val slot = CopySlot(10, 30, ItemStack(Items.STONE, 12), "Inventory copy") { activations++ }
        check(slot.mouseClicked(mouse(InputConstants.MOUSE_BUTTON_LEFT), false))
        check(activations == 1)
        slot.mouseReleased(mouse(InputConstants.MOUSE_BUTTON_LEFT))
        check(activations == 1) // Press plus release must not activate twice.
        check(!slot.mouseClicked(mouse(InputConstants.MOUSE_BUTTON_RIGHT), false))
        check(!slot.mouseClicked(mouse(0), false))
        check(!slot.mouseClicked(mouse(InputConstants.MOUSE_BUTTON_LEFT, 9.0), false))
        check(activations == 1)
        slot.isFocused = true
        check(slot.keyPressed(key(InputConstants.KEY_RETURN)))
        check(slot.keyPressed(key(InputConstants.KEY_NUMPADENTER)))
        check(slot.keyPressed(key(InputConstants.KEY_SPACE)))
        check(activations == 4)
        slot.active = false
        check(!slot.mouseClicked(mouse(InputConstants.MOUSE_BUTTON_LEFT), false))
        check(!slot.keyPressed(key(InputConstants.KEY_RETURN)))
        slot.active = true
        net.minecraft.client.gui.components.AbstractWidget::class.java.getDeclaredField("visible").apply { isAccessible = true }.setBoolean(slot, false)
        check(!slot.mouseClicked(mouse(InputConstants.MOUSE_BUTTON_LEFT), false))
        check(!slot.keyPressed(key(InputConstants.KEY_RETURN)))
        check(activations == 4)

        val nativeSlot = CopySlot(10, 30, ItemStack(Items.STONE), "Save item", size = 18) { activations++ }
        check(nativeSlot.width == 18 && nativeSlot.height == 18)
        check(!nativeSlot.mouseClicked(mouse(InputConstants.MOUSE_BUTTON_LEFT, 28.0), false))

        // Kit grid passes interactive=false: preview still exposes stack/count narration.
        val preview = CopySlot(10, 30, ItemStack(Items.DIAMOND_SWORD), "Equipment preview", false) { error("Read-only kit activated") }
        preview.isFocused = true
        check(preview.isMouseOver(12.0, 32.0))
        check(preview.message.string.contains("Equipment preview") && preview.message.string.contains("×1"))
        for (button in listOf(InputConstants.MOUSE_BUTTON_LEFT, InputConstants.MOUSE_BUTTON_RIGHT)) {
            check(!preview.mouseClicked(mouse(button), false))
            preview.mouseReleased(mouse(button))
        }
        for (code in listOf(InputConstants.KEY_RETURN, InputConstants.KEY_NUMPADENTER, InputConstants.KEY_SPACE)) check(!preview.keyPressed(key(code)))

        for (button in listOf(InputConstants.MOUSE_BUTTON_LEFT, 0, 2)) check(storageRemovalSlot(400, 240, 10, 30, mouse(button)) == null)
        check(storageRemovalSlot(400, 240, 10, 30, mouse(InputConstants.MOUSE_BUTTON_RIGHT)) == 0)
        for (y in listOf(-1.0, 25.0, 220.0, 239.0)) {
            check(!storageContentContains(400, 240, 12.0, y))
            check(storageGridSlot(400, 240, 10, y.toInt(), 12.0, y) == null)
            check(storageRemovalSlot(400, 240, 10, y.toInt(), mouse(InputConstants.MOUSE_BUTTON_RIGHT, y = y)) == null)
        }
        check(storageContentContains(400, 240, 0.0, 26.0))
        check(!storageContentContains(400, 240, 400.0, 30.0))
        check(storageGridSlot(400, 240, 10, -50, 12.0, 30.0) == 36) // Scrolled grid can start above viewport.
        check(storageGridSlot(400, 240, 10, null, 12.0, 30.0) == null)
        println("StorageUICheck passed: chest shortcut/editing routes, template card layout, native buttons/keys, viewport routing, single activation, read-only kit preview")
    }
}
