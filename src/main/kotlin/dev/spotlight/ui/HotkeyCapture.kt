package dev.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants

internal object HotkeyCapture {
    val codes: Map<String, Int> = InputConstants::class.java.fields
        .filter { it.name.startsWith("KEY_") && it.type == Int::class.javaPrimitiveType }
        .associate { it.name.removePrefix("KEY_") to it.getInt(null) }
    val modifierCodes: Set<Int> = listOf("LCONTROL", "RCONTROL", "LSHIFT", "RSHIFT", "LALT", "RALT", "LSUPER", "RSUPER")
        .mapNotNull { codes[it] }.toSet()
    private val canonical = mapOf("RETURN" to "ENTER", "EQUALS" to "EQUAL", "LBRACKET" to "LEFT_BRACKET",
        "RBRACKET" to "RIGHT_BRACKET", "GRAVE" to "GRAVE_ACCENT", "CAPSLOCK" to "CAPS_LOCK",
        "SCROLLLOCK" to "SCROLL_LOCK", "NUMLOCK" to "NUM_LOCK", "PRINTSCREEN" to "PRINT_SCREEN",
        "NUMPADENTER" to "KP_ENTER", "NUMPADEQUALS" to "KP_EQUAL", "ADD" to "KP_ADD", "MULTIPLY" to "KP_MULTIPLY")
    // 1.21.11 names the keypad decimal key "keypad.decimal" (26.3 uses "keypad.period").
    private val special by lazy { mapOf(
        InputConstants.getKey("key.keyboard.keypad.divide").value to "KP_DIVIDE",
        InputConstants.getKey("key.keyboard.keypad.subtract").value to "KP_SUBTRACT",
        InputConstants.getKey("key.keyboard.keypad.decimal").value to "KP_DECIMAL",
    ) }

    fun keyName(code: Int): String? {
        special[code]?.let { return it }
        val raw = codes.entries.firstOrNull { it.value == code }?.key ?: return null
        return canonical[raw] ?: raw.replace(Regex("^NUMPAD([0-9])$"), "KP_$1")
    }

    fun modifierNames(bits: Int, mac: Boolean): List<String> = listOfNotNull(
        if (bits and 2 != 0 || (mac && bits and 8 != 0)) "CTRL" else null,
        if (bits and 4 != 0) "ALT" else null,
        if (bits and 1 != 0) "SHIFT" else null,
        if (!mac && bits and 8 != 0) "SUPER" else null,
    )

    fun chord(code: Int, bits: Int, mac: Boolean): String? {
        val name = keyName(code) ?: return null
        return (modifierNames(bits, mac) + name).joinToString("+")
    }
}
