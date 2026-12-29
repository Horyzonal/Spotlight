package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import org.lwjgl.glfw.GLFW

internal object HotkeyCapture {
    const val MODIFIER_MASK: Int =
        GLFW.GLFW_MOD_SHIFT or GLFW.GLFW_MOD_CONTROL or GLFW.GLFW_MOD_ALT or GLFW.GLFW_MOD_SUPER

    val codes: Map<String, Int> = InputConstants::class.java.fields
        .filter { it.name.startsWith("KEY_") && it.type == Int::class.javaPrimitiveType }
        .associate { it.name.removePrefix("KEY_") to it.getInt(null) }
    val modifierCodes: Set<Int> = listOf("LCONTROL", "RCONTROL", "LSHIFT", "RSHIFT", "LALT", "RALT", "LGUI", "RGUI", "LSUPER", "RSUPER")
        .mapNotNull { codes[it] }.toSet()
    private val canonical = mapOf("RETURN" to "ENTER", "EQUALS" to "EQUAL", "LBRACKET" to "LEFT_BRACKET",
        "RBRACKET" to "RIGHT_BRACKET", "GRAVE" to "GRAVE_ACCENT", "CAPSLOCK" to "CAPS_LOCK",
        "SCROLLLOCK" to "SCROLL_LOCK", "NUMLOCK" to "NUM_LOCK", "PRINTSCREEN" to "PRINT_SCREEN",
        "NUMPADENTER" to "KP_ENTER", "NUMPADEQUALS" to "KP_EQUAL", "ADD" to "KP_ADD", "MULTIPLY" to "KP_MULTIPLY")
    private val special by lazy { mapOf(
        InputConstants.getKey("key.keyboard.keypad.divide").value to "KP_DIVIDE",
        InputConstants.getKey("key.keyboard.keypad.subtract").value to "KP_SUBTRACT",
        InputConstants.getKey("key.keyboard.keypad.decimal").value to "KP_DECIMAL",
    ) }

    fun hasNoModifiers(bits: Int): Boolean = (bits and MODIFIER_MASK) == 0

    fun keyName(code: Int): String? {
        special[code]?.let { return it }
        val raw = codes.entries.firstOrNull { it.value == code }?.key ?: return null
        return canonical[raw] ?: raw.replace(Regex("^NUMPAD([0-9])$"), "KP_$1")
    }

    fun modifierNames(bits: Int, mac: Boolean): List<String> = listOfNotNull(
        if (bits and GLFW.GLFW_MOD_CONTROL != 0 || (mac && bits and GLFW.GLFW_MOD_SUPER != 0)) "CTRL" else null,
        if (bits and GLFW.GLFW_MOD_ALT != 0) "ALT" else null,
        if (bits and GLFW.GLFW_MOD_SHIFT != 0) "SHIFT" else null,
        if (!mac && bits and GLFW.GLFW_MOD_SUPER != 0) "SUPER" else null,
    )

    fun modifierBit(code: Int): Int = when (code) {
        codes["LSHIFT"] -> GLFW.GLFW_MOD_SHIFT
        codes["RSHIFT"] -> GLFW.GLFW_MOD_SHIFT
        codes["LCONTROL"] -> GLFW.GLFW_MOD_CONTROL
        codes["RCONTROL"] -> GLFW.GLFW_MOD_CONTROL
        codes["LALT"] -> GLFW.GLFW_MOD_ALT
        codes["RALT"] -> GLFW.GLFW_MOD_ALT
        codes["LSUPER"] -> GLFW.GLFW_MOD_SUPER
        codes["RSUPER"] -> GLFW.GLFW_MOD_SUPER
        else -> 0
    }

    fun chord(code: Int, bits: Int, mac: Boolean): String? {
        val name = keyName(code) ?: return null
        return (modifierNames(bits, mac) + name).joinToString("+")
    }
}
