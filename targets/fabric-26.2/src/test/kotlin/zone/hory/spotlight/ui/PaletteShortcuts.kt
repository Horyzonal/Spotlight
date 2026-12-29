package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.input.KeyEvent
import org.lwjgl.glfw.GLFW

object PaletteShortcutsCheck {
    @JvmStatic fun main(args: Array<String>) {
        for (columns in listOf(1, 3)) {
            check(paletteHistoryFocused(columns, inputFocused = true, rowFocused = false))
            check(!paletteHistoryFocused(columns, inputFocused = false, rowFocused = false))
        }
        check(paletteHistoryFocused(1, inputFocused = false, rowFocused = true))
        check(!paletteHistoryFocused(3, inputFocused = false, rowFocused = true))
        val normal = paletteViewport(960, 540, 2, 960, 1920)
        val highScale = paletteViewport(480, 270, 4, 960, 1920)
        check(normal.width == highScale.width && normal.height == highScale.height)
        check(normal.scale == 1.5f && highScale.scale == 0.75f)
        check(paletteViewport(960, 540, 2, 960, 1920, 50).scale == 0.75f)
        check(paletteViewport(960, 540, 2, 960, 1920, 200).height == 240)
        check(normal.width == 640 && normal.height == 360)
        check(paletteViewport(855, 537, 4, 1710, 3420) == PaletteViewport(1f, 855, 537))
        check(paletteViewport(520, 320, 2, 520, 1040) == PaletteViewport(1f, 520, 320))
        check(paletteActionLayout(540, 50, 30, 4, 176) == (4 to 176))
        val small = paletteActionLayout(260, 50, 30, 4, 176)
        check(small.first >= 1 && small.second < 176 && small.first * 30 + small.second <= 260 - 96 - 50)
        check(paletteListRows(540, 40, 30) == 9)
        check(paletteListRows(360, 40, 30) == 7)
        check(paletteGridRows(270, 30) == 4)
        check(270 / paletteGridRows(270, 30) == 67)
        check(paletteGridRows(288, 24) == 6)
        check(288 / paletteGridRows(288, 24) == 48)
        check(paletteGridRows(120, 24) == 1)
        check(paletteGridRows(24, 24) == 1)
        check(paletteGridOffset(0, 0, 3, 3) == 0)
        check(paletteGridOffset(8, 0, 3, 3) == 0)
        check(paletteGridOffset(9, 0, 3, 3) == 3)
        check(paletteGridOffset(2, 9, 3, 3) == 0)
        check(paletteGridOffset(17, 0, 3, 3) == 9)
        check(paletteGridOffset(9, 0, 3, 1) == 7)
        check(paletteShortcut(InputConstants.KEY_A, true, false, false, false) == null)
        check(paletteShortcut(InputConstants.KEY_A, true, true, false, false) == PaletteShortcut.ALIAS)
        check(paletteShortcut(InputConstants.KEY_H, true, true, false, false) == PaletteShortcut.HOTKEY)
        check(paletteShortcut(InputConstants.KEY_A, false, true, false, false) == null)
        check(paletteShortcut(InputConstants.KEY_E, true, false, false, false) == PaletteShortcut.SELECTOR)
        check(paletteShortcut(InputConstants.KEY_E, true, false, false, true) == PaletteShortcut.EDIT)
        check(paletteShortcut(InputConstants.KEY_DELETE, false, false, false, false) == null)
        check(paletteShortcut(InputConstants.KEY_DELETE, false, false, false, true) == null)
        check(paletteShortcut(InputConstants.KEY_BACKSPACE, true, false, false, true) == null)
        check(paletteShortcut(InputConstants.KEY_D, true, true, false, true) == PaletteShortcut.DELETE)
        check(paletteShortcut(InputConstants.KEY_D, true, true, false, false) == null)
        check(paletteShortcut(InputConstants.KEY_D, true, false, false, true) == null)
        check(paletteShortcut(InputConstants.KEY_D, false, true, false, true) == null)
        check(paletteShortcut(InputConstants.KEY_D, true, true, true, true) == null)
        check(paletteShortcut(InputConstants.KEY_TAB, false, false, false, true) == null)
        for (reverse in listOf(false, true)) check(paletteShortcut(InputConstants.KEY_TAB, true, reverse, false, false) == null)
        check(paletteShortcut(InputConstants.KEY_K, true, false, true, false) == null)
        check(paletteShortcut(InputConstants.KEY_F1, false, false, false, false) == PaletteShortcut.MENU)
        check(paletteShortcut(InputConstants.KEY_3, true, false, false, false) == PaletteShortcut.MACROS)
                for (tab in 0..2) {
                    check(cyclePaletteTab(tab, false) == (tab + 1) % 3)
                    check(cyclePaletteTab(cyclePaletteTab(tab, false), true) == tab)
                }
                check(cyclePaletteTab(2, false) == 0)
                check(cyclePaletteTab(0, true) == 2)
                check(slashCommandName("/give @s stone") == "give")
        check(slashCommandName("/minecraft:give\t@s") == "minecraft:give")
        check(slashCommandName("/") == null)
        check(slashCommandName("give") == null)
        
        check(primaryModifier(KeyEvent(InputConstants.KEY_A, 0, GLFW.GLFW_MOD_SUPER)) == macShortcuts)
        check(primaryModifier(KeyEvent(InputConstants.KEY_A, 0, GLFW.GLFW_MOD_CONTROL)) != macShortcuts)
        for (modifier in listOf(0, GLFW.GLFW_MOD_SHIFT, GLFW.GLFW_MOD_ALT)) {
            check(!primaryModifier(KeyEvent(InputConstants.KEY_A, 0, modifier)))
        }
        val primary = if (macShortcuts) GLFW.GLFW_MOD_SUPER else GLFW.GLFW_MOD_CONTROL
        val selectAll = KeyEvent(InputConstants.KEY_A, 0, primary)
        check(selectAll.key() == InputConstants.KEY_A && selectAll.input() == selectAll.key())
        check(selectAll.isSelectAll)
        check(!KeyEvent(InputConstants.KEY_A, 0, primary or GLFW.GLFW_MOD_SHIFT).isSelectAll)
        check(!KeyEvent(InputConstants.KEY_A, 0, primary or GLFW.GLFW_MOD_ALT).isSelectAll)
        MultilineInputCheck.main(emptyArray())
        checkMacroLocationSelection()
        CommandHistoryCheck.run()
        println("Palette shortcut and history checks passed")
    }
}
