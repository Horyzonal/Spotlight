package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import org.lwjgl.sdl.SDLKeycode

internal object HotkeyCapture {
    const val MODIFIER_MASK: Int =
        SDLKeycode.SDL_KMOD_SHIFT or SDLKeycode.SDL_KMOD_CTRL or SDLKeycode.SDL_KMOD_ALT or SDLKeycode.SDL_KMOD_GUI

    val codes: Map<String, Int> = InputConstants::class.java.fields
        .filter { it.name.startsWith("KEY_") && it.type == Int::class.javaPrimitiveType }
        .associate { it.name.removePrefix("KEY_") to it.getInt(null) }
    val modifierCodes: Set<Int> = listOf("LCONTROL", "RCONTROL", "LSHIFT", "RSHIFT", "LALT", "RALT", "LGUI", "RGUI")
        .mapNotNull { codes[it] }.toSet()
    private val canonical = mapOf("RETURN" to "ENTER", "EQUALS" to "EQUAL", "LBRACKET" to "LEFT_BRACKET",
        "RBRACKET" to "RIGHT_BRACKET", "GRAVE" to "GRAVE_ACCENT", "CAPSLOCK" to "CAPS_LOCK",
        "SCROLLLOCK" to "SCROLL_LOCK", "NUMLOCK" to "NUM_LOCK", "PRINTSCREEN" to "PRINT_SCREEN",
        "NUMPADENTER" to "KP_ENTER", "NUMPADEQUALS" to "KP_EQUAL", "ADD" to "KP_ADD", "MULTIPLY" to "KP_MULTIPLY")
    private val special by lazy { mapOf(
        InputConstants.getKey("key.keyboard.keypad.divide").value to "KP_DIVIDE",
        InputConstants.getKey("key.keyboard.keypad.subtract").value to "KP_SUBTRACT",
        InputConstants.getKey("key.keyboard.keypad.period").value to "KP_DECIMAL",
    ) }

    fun hasNoModifiers(bits: Int): Boolean = (bits and MODIFIER_MASK) == 0

    fun keyName(code: Int): String? {
        special[code]?.let { return it }
        val raw = codes.entries.firstOrNull { it.value == code }?.key ?: return null
        return canonical[raw] ?: raw.replace(Regex("^NUMPAD([0-9])$"), "KP_$1")
    }

    fun modifierNames(bits: Int, mac: Boolean): List<String> = listOfNotNull(
        if (bits and SDLKeycode.SDL_KMOD_CTRL != 0 || (mac && bits and SDLKeycode.SDL_KMOD_GUI != 0)) "CTRL" else null,
        if (bits and SDLKeycode.SDL_KMOD_ALT != 0) "ALT" else null,
        if (bits and SDLKeycode.SDL_KMOD_SHIFT != 0) "SHIFT" else null,
        if (!mac && bits and SDLKeycode.SDL_KMOD_GUI != 0) "SUPER" else null,
    )

    fun modifierBit(code: Int): Int = when (code) {
        codes["LSHIFT"] -> SDLKeycode.SDL_KMOD_LSHIFT
        codes["RSHIFT"] -> SDLKeycode.SDL_KMOD_RSHIFT
        codes["LCONTROL"] -> SDLKeycode.SDL_KMOD_LCTRL
        codes["RCONTROL"] -> SDLKeycode.SDL_KMOD_RCTRL
        codes["LALT"] -> SDLKeycode.SDL_KMOD_LALT
        codes["RALT"] -> SDLKeycode.SDL_KMOD_RALT
        codes["LGUI"] -> SDLKeycode.SDL_KMOD_LGUI
        codes["RGUI"] -> SDLKeycode.SDL_KMOD_RGUI
        else -> 0
    }

    fun chord(code: Int, bits: Int, mac: Boolean): String? {
        val name = keyName(code) ?: return null
        return (modifierNames(bits, mac) + name).joinToString("+")
    }
}
