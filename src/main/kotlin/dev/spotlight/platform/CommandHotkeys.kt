package dev.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.input.InputQuirks

internal fun hotkeyCode(name: String): Int? {
    val key = when (name) {
        "PAGEUP" -> "page.up"
        "PAGEDOWN" -> "page.down"
        else -> name.lowercase().replace("kp_", "keypad.").replace('_', '.')
    }
    return try {
        InputConstants.getKey("key.keyboard.$key").value.takeUnless { it == InputConstants.UNKNOWN.value }
    } catch (_: IllegalArgumentException) { null }
}

internal object CommandHotkeys {
    private var held = emptySet<String>()

    private val warned = mutableSetOf<String>()
    private val modifiers = mapOf(
        "CTRL" to listOf(InputConstants.KEY_LCONTROL, InputConstants.KEY_RCONTROL),
        "ALT" to listOf(InputConstants.KEY_LALT, InputConstants.KEY_RALT),
        "SHIFT" to listOf(InputConstants.KEY_LSHIFT, InputConstants.KEY_RSHIFT),
        "SUPER" to listOf(InputConstants.KEY_LSUPER, InputConstants.KEY_RSUPER),
    )

    private class Binding(val id: String, val code: Int?, val mods: Set<String>)
    private var compiledRevision = -1
    private var compiled = emptyList<Binding>()
    private fun bindings(): List<Binding> {
        val settings = Spotlight.settings()
        if (settings.hotkeyRevision != compiledRevision) {
            compiledRevision = settings.hotkeyRevision
            compiled = settings.hotkeysView.map { (id, chord) ->
                val parts = chord.split('+')
                val code = hotkeyCode(parts.last())
                if (code == null && warned.add(chord)) notifySpotlight("Unsupported platform hotkey: $chord")
                Binding(id, code, parts.dropLast(1).toSet())
            }
        }
        return compiled
    }

    fun tick() {
        val client = Minecraft.getInstance()
        fun down(code: Int) = InputConstants.isKeyDown(client.window, code)
        val rawModifiers = modifiers.filterValues { keys -> keys.any(::down) }.keys
        // On macOS Cmd is the primary modifier: treat it as CTRL so one binding works with Cmd or Ctrl.
        val activeModifiers = if (InputQuirks.REPLACE_CTRL_KEY_WITH_CMD_KEY && "SUPER" in rawModifiers)
            rawModifiers - "SUPER" + "CTRL" else rawModifiers
        val pressed = bindings().filter { it.mods == activeModifiers && it.code?.let(::down) == true }.mapTo(mutableSetOf()) { it.id }
        val newlyPressed = pressed - held
        held = pressed
        if (!client.isWindowActive || client.gui.screen() != null || client.gui.overlay() != null || client.player == null) return
        for (id in newlyPressed) {
            try {
                val command = Spotlight.allCommands().firstOrNull { it.id == id } ?: continue
                Spotlight.dispatch(command)
            } catch (failure: Exception) { notifySpotlight(failure.message ?: "Command failed") }
            if (client.gui.screen() != null) break
        }
    }
}
