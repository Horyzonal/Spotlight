package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.input.KeyEvent

object MenuLayoutCheck {
    @JvmStatic fun main(args: Array<String>) {
        for (size in 0..25) for (pageSize in 1..10) for (page in -1..30) {
            check(clampedPage(page, size, pageSize) == page.coerceIn(0, ((size - 1) / pageSize).coerceAtLeast(0)))
        }
        check(menuRows(emptyList()).isEmpty())
        check(menuOffset(emptyList(), 0, 0, 1) == 0)
        check(menuRows(listOf("", "")).map { it.actionIndex } == listOf(0, 1))
        val rows = menuRows(listOf("Navigation", "Command", "Locations", "Tools", "Navigation"))
        check(rows.filter { it.actionIndex < 0 }.map { it.heading } == listOf("Navigation", "Command", "Locations", "Tools"))
        check(rows.filter { it.actionIndex >= 0 }.map { it.actionIndex } == listOf(0, 4, 1, 2, 3))
        for (count in 1..rows.size) {
            for (selected in 0..4) {
                for (offset in 0..rows.size) {
                    val start = menuOffset(rows, selected, offset, count)
                    val row = rows.indexOfFirst { it.actionIndex == selected }
                    check(row in start until start + count)
                    check(start in 0..rows.size - count)
                    if (count > 1 && rows[row - 1].actionIndex < 0) check(start < row)
                }
            }
        }
        val actions = listOf(
            PaletteMenuAction("Open", shortcut = "Cmd+O", group = "Navigation") {},
            PaletteMenuAction("Delete", enabled = false, shortcut = "Cmd+D", group = "Tools") {},
            PaletteMenuAction("Settings", shortcut = "Cmd+,", group = "Tools") {},
            PaletteMenuAction("Back", shortcut = "Alt+Left", group = "Navigation") {},
            PaletteMenuAction("Help") {},
        )
        val all = commandMenuRows(actions, "")
        check(all == menuRows(actions.map { it.group }))
        check(commandMenuRows(actions, "  ") == all)
        check(commandMenuRows(emptyList(), "").isEmpty())
        check(commandMenuRows(actions, "missing").isEmpty())
        check(commandMenuRows(actions, "  SETTINGS ") == listOf(MenuRow(heading = "Tools"), MenuRow(actionIndex = 2)))
        check(commandMenuRows(actions, "cmd+, ") == listOf(MenuRow(heading = "Tools"), MenuRow(actionIndex = 2)))
        val tools = commandMenuRows(actions, "tOoLs")
        check(tools == listOf(MenuRow(heading = "Tools"), MenuRow(actionIndex = 1), MenuRow(actionIndex = 2)))
        val navigation = commandMenuRows(actions, "NAVIGATION")
        check(navigation == listOf(MenuRow(heading = "Navigation"), MenuRow(actionIndex = 0), MenuRow(actionIndex = 3)))
        check(commandMenuRows(actions, "Help") == listOf(MenuRow(actionIndex = 4)))
        check(commandMenuRows(actions, "Cmd").filter { it.actionIndex >= 0 }.map { it.actionIndex } == listOf(0, 1, 2))
        check(!actions[tools[1].actionIndex].enabled)
        check(commandMenuSelection(actions, tools, 1) == 2)
        check(commandMenuSelection(actions, tools, 2) == 2)
        check(commandMenuSelection(actions, navigation, 2) == 0)
        check(commandMenuSelection(actions, navigation, 2, -1) == 3)
        check(commandMenuSelection(actions, all, 0, 1) == 3)
        check(commandMenuSelection(actions, all, 3, 1) == 2)
        check(commandMenuSelection(actions, all, 0, -1) == 4)
        check(commandMenuSelection(actions, all, 4, 1) == 0)
        check(commandMenuSelection(actions, commandMenuRows(actions, "Delete"), 0) == -1)
        check(commandMenuSelection(actions, emptyList(), 0, 1) == -1)
        for (query in listOf("", "Tools", "Navigation", "Cmd", "Back", "missing")) {
            val filtered = commandMenuRows(actions, query)
            for (count in 1..filtered.size) for (row in filtered.filter { it.actionIndex >= 0 }) {
                val start = menuOffset(filtered, row.actionIndex, filtered.size, count)
                check(filtered.indexOf(row) in start until start + count)
            }
        }
        val primary = if (macShortcuts) org.lwjgl.glfw.GLFW.GLFW_MOD_SUPER else org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL
        for ((key, character) in listOf(InputConstants.KEY_A to 'a', InputConstants.KEY_C to 'c',
            InputConstants.KEY_V to 'v', InputConstants.KEY_X to 'x')) {
            check(commandMenuTextEdit(KeyEvent(key, character.code, primary)))
            check(!commandMenuTextEdit(KeyEvent(key, character.code, 0)))
        }
        check(!commandMenuTextEdit(KeyEvent(InputConstants.KEY_A, 'a'.code, primary or 1)))
        check(!commandMenuTextEdit(KeyEvent(InputConstants.KEY_A, 'a'.code, primary or org.lwjgl.glfw.GLFW.GLFW_MOD_ALT)))
        for (key in listOf(InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT, InputConstants.KEY_HOME,
            InputConstants.KEY_END, InputConstants.KEY_BACKSPACE, InputConstants.KEY_DELETE)) {
            for (modifiers in listOf(0, primary, primary or 1)) {
                check(commandMenuTextEdit(KeyEvent(key, 0, modifiers)))
            }
        }
        for (key in listOf(InputConstants.KEY_K, InputConstants.KEY_F1, InputConstants.KEY_1,
            InputConstants.KEY_RETURN, InputConstants.KEY_TAB, InputConstants.KEY_SPACE)) {
            check(!commandMenuTextEdit(KeyEvent(key, 0, primary)))
        }
        val first = java.util.UUID.randomUUID()
        val second = java.util.UUID.randomUUID()
        val drafts = ChatDrafts(null)
        val connection = Any()
        check(!drafts.updateConnection(connection))
        drafts.edit("public")
        drafts.select(first)
        check(drafts.value == "")
        drafts.edit("first")
        drafts.select(second)
        drafts.edit("second")
        drafts.select(first)
        check(drafts.value == "first")
        drafts.edit("")
        drafts.select(null)
        check(drafts.value == "public")
        drafts.select(second)
        check(drafts.value == "second")
        check(!drafts.updateConnection(connection))
        check(drafts.updateConnection(null))
        check(drafts.value == "")
        drafts.select(null)
        check(drafts.value == "")
        drafts.select(first)
        check(drafts.value == "")
        drafts.edit("offline")
        check(drafts.updateConnection(Any()))
        check(drafts.value == "")
        for (width in 0..32) {
            val travel = (width - 8).coerceAtLeast(0)
            val offsets = listOf(-1.0, 0.0, 0.25, 0.5, 0.75, 1.0, 2.0)
                .map { spotlightSliderHandleOffset(width, it) }
            check(offsets.all { it in 0..travel })
            check(offsets.zipWithNext().all { (left, right) -> left <= right })
            check(offsets.first() == 0 && offsets.last() == travel)
            check(offsets.all { it + minOf(8, width) <= width })
        }
        println("Menu layout, command search, chat draft and slider geometry checks passed")
    }
}
