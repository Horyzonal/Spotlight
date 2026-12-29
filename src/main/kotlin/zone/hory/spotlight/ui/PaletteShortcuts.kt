package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.InputQuirks

internal data class PaletteViewport(val scale: Float, val width: Int, val height: Int)

internal fun paletteViewport(guiWidth: Int, guiHeight: Int, guiScale: Int, screenWidth: Int, framebufferWidth: Int, sizePercent: Int = 100): PaletteViewport {
    val density = (framebufferWidth.toDouble() / screenWidth.coerceAtLeast(1)).coerceIn(1.0, 4.0)
    val base = (density / guiScale.coerceAtLeast(1)).toFloat()
    val automatic = minOf(base * 2, guiWidth / 576f, guiHeight / 360f).coerceAtLeast(base)
    val scale = minOf(automatic * sizePercent / 100f, guiWidth / 360f, guiHeight / 240f)
    return PaletteViewport(scale, (guiWidth / scale).toInt().coerceAtLeast(1), (guiHeight / scale).toInt().coerceAtLeast(1))
}

internal fun paletteActionLayout(height: Int, footer: Int, rowHeight: Int, resultRows: Int, preferredFacts: Int): Pair<Int, Int> {
    val available = (height - 96 - footer).coerceAtLeast(rowHeight)
    val rows = resultRows.coerceAtLeast(1).coerceAtMost(((available - minOf(preferredFacts, 40)).coerceAtLeast(rowHeight) / rowHeight).coerceAtLeast(1))
    return rows to (available - rows * rowHeight).coerceIn(0, preferredFacts)
}

internal fun paletteHistoryFocused(columns: Int, inputFocused: Boolean, rowFocused: Boolean): Boolean =
    inputFocused || (columns == 1 && rowFocused)

internal fun paletteListRows(height: Int, footer: Int, rowHeight: Int) =
    ((height - 90 - footer) / rowHeight).coerceIn(1, 9)

internal fun paletteGridRows(listHeight: Int, listRowHeight: Int): Int {
    val previousRows = (listHeight / maxOf(72, listRowHeight)).coerceAtLeast(1)
    val targetHeight = (listHeight / previousRows * 2 / 3).coerceAtLeast(listRowHeight)
    return (listHeight / targetHeight).coerceAtLeast(1)
}

internal fun paletteGridOffset(selected: Int, offset: Int, visibleRows: Int, columns: Int): Int {
    val firstRow = offset / columns
    val selectedRow = selected / columns
    return when {
        selectedRow < firstRow -> selectedRow * columns
        selectedRow >= firstRow + visibleRows -> (selectedRow - visibleRows + 1) * columns
        else -> firstRow * columns
    }
}

internal val macShortcuts = InputQuirks.REPLACE_CTRL_KEY_WITH_CMD_KEY
internal val primaryModifierLabel = if (macShortcuts) "Cmd" else "Ctrl"
internal fun primaryModifier(event: KeyEvent): Boolean = event.hasControlDownWithQuirk()

internal enum class PaletteShortcut {
    ALL, LOCATIONS, MACROS, CYCLE_TABS, MENU, ALIAS, HOTKEY, FAVORITE, CATALOGS, SELECTOR, ADD, EDIT, DELETE, SYNC, CLOSE,
}


internal fun paletteShortcut(key: Int, control: Boolean, shift: Boolean, alt: Boolean, locations: Boolean): PaletteShortcut? {
    if (alt) return null
    if (!control) return when {
        key == InputConstants.KEY_F1 -> PaletteShortcut.MENU

        else -> null
    }
    if (shift) return when (key) {
        InputConstants.KEY_A -> PaletteShortcut.ALIAS
        InputConstants.KEY_H -> PaletteShortcut.HOTKEY
        InputConstants.KEY_D -> if (locations) PaletteShortcut.DELETE else null
        else -> null
    }
    return when (key) {
        InputConstants.KEY_1 -> PaletteShortcut.ALL
        InputConstants.KEY_2 -> PaletteShortcut.LOCATIONS
                InputConstants.KEY_3 -> PaletteShortcut.MACROS
        InputConstants.KEY_K -> PaletteShortcut.MENU
        InputConstants.KEY_F -> PaletteShortcut.FAVORITE
        InputConstants.KEY_L -> PaletteShortcut.CATALOGS
        InputConstants.KEY_E -> if (locations) PaletteShortcut.EDIT else PaletteShortcut.SELECTOR
        InputConstants.KEY_N -> if (locations) PaletteShortcut.ADD else null
        InputConstants.KEY_S -> if (locations) PaletteShortcut.SYNC else null
        InputConstants.KEY_W -> PaletteShortcut.CLOSE
        else -> null
    }
}

internal fun cyclePaletteTab(current: Int, reverse: Boolean): Int = Math.floorMod(current + if (reverse) -1 else 1, 3)

internal fun displayChord(chord: String): String = chord.split('+').joinToString("+") { part ->
    when (part) {
        "CTRL" -> primaryModifierLabel
        "SUPER" -> if (macShortcuts) "Cmd" else "Super"
        "ALT" -> if (macShortcuts) "Option" else "Alt"
        "SHIFT" -> "Shift"
        else -> part.lowercase().split('_').joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
    }
}

internal fun slashCommandName(text: String): String? =
    text.takeIf { it.startsWith('/') }?.drop(1)?.takeWhile { !it.isWhitespace() }?.takeIf { it.isNotEmpty() }
