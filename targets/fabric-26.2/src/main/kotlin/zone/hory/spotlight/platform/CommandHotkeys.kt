package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.core.HotkeyMatcher
import zone.hory.spotlight.ui.HotkeyCapture
import zone.hory.spotlight.ui.HotkeyCaptureScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.input.InputQuirks
import net.minecraft.client.input.KeyEvent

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
    private var matched = emptySet<String>()
    private val pressOrder = LinkedHashSet<String>()
    private val codes = InputConstants::class.java.fields
        .filter { it.name.startsWith("KEY_") && it.type == Int::class.javaPrimitiveType }
        .associate { it.name.removePrefix("KEY_") to it.getInt(null) }
    private val names = mapOf(
        "ENTER" to "RETURN", "EQUAL" to "EQUALS", "LEFT_BRACKET" to "LBRACKET",
        "RIGHT_BRACKET" to "RBRACKET", "GRAVE_ACCENT" to "GRAVE", "CAPS_LOCK" to "CAPSLOCK",
        "SCROLL_LOCK" to "SCROLLLOCK", "NUM_LOCK" to "NUMLOCK", "PRINT_SCREEN" to "PRINTSCREEN",
        "KP_ENTER" to "NUMPADENTER", "KP_EQUAL" to "NUMPADEQUALS", "KP_ADD" to "ADD", "KP_MULTIPLY" to "MULTIPLY",
    )
    internal val specialCodes by lazy {
        mapOf(
            "KP_DIVIDE" to InputConstants.getKey("key.keyboard.keypad.divide").value,
            "KP_SUBTRACT" to InputConstants.getKey("key.keyboard.keypad.subtract").value,
            "KP_DECIMAL" to InputConstants.getKey("key.keyboard.keypad.decimal").value,
        )
    }
    private val lockKeyCodes by lazy {
        listOfNotNull(codes["NUMLOCK"], codes["CAPSLOCK"], codes["SCROLLLOCK"]).toSet()
    }
    private val warned = mutableSetOf<String>()
    internal val modifiers = mapOf(
        "CTRL" to listOf("LCONTROL", "RCONTROL"),
        "ALT" to listOf("LALT", "RALT"),
        "SHIFT" to listOf("LSHIFT", "RSHIFT"),
        "SUPER" to listOf("LSUPER", "RSUPER"),
    )
    private val modifierCodeSet by lazy { modifiers.values.flatten().mapNotNull { codes[it] }.toSet() }
    private val kpRegex = Regex("^KP_([0-9])$")

    // Reverse lookup for physically held non-modifier keys (excluding lock keys).
    private val scanCodeToToken: Map<Int, String> by lazy {
        val reverse = mutableMapOf<Int, String>()
        val reverseNames = names.entries.associate { (canonical, raw) -> raw to canonical }
        for ((raw, code) in codes) {
            if (code in modifierCodeSet || code in lockKeyCodes) continue
            val canonical = reverseNames[raw] ?: raw.replace(Regex("^NUMPAD([0-9])$"), "KP_$1")
            reverse.putIfAbsent(code, canonical)
        }
        for ((canonical, code) in specialCodes) {
            reverse.putIfAbsent(code, canonical)
        }
        reverse
    }

    private var compiledRevision = -1
    private var compiled = emptyList<HotkeyMatcher.Binding>()

    private fun bindings(): List<HotkeyMatcher.Binding> {
        val settings = Spotlight.settings()
        if (settings.hotkeyRevision != compiledRevision) {
            compiledRevision = settings.hotkeyRevision
            compiled = settings.hotkeysView.mapNotNull { (id, chord) ->
                val parts = chord.split('+')
                val keyName = parts.last()
                val rawKey = names[keyName] ?: keyName.replace(kpRegex, "NUMPAD$1")
                val code = codes[rawKey] ?: specialCodes[keyName]
                if (code == null) {
                    if (warned.add(chord)) notifySpotlight("Unsupported platform hotkey: $chord")
                    return@mapNotNull null
                }
                val options = settings.hotkeySettings(id)
                HotkeyMatcher.Binding(id, parts, options)
            }
        }
        return compiled
    }

    private fun pollPressedKeys(): Set<String> {
        val pressed = LinkedHashSet<String>()
        fun down(name: String) = codes[name]?.let { InputConstants.isKeyDown(Minecraft.getInstance().window, it) } == true
        val rawModifiers = modifiers.filterValues { keys -> keys.any(::down) }.keys
        // On macOS Cmd is the primary modifier: treat it as CTRL so one binding works with Cmd or Ctrl.
        val activeModifiers = if (InputQuirks.REPLACE_CTRL_KEY_WITH_CMD_KEY && "SUPER" in rawModifiers) {
            rawModifiers - "SUPER" + "CTRL"
        } else rawModifiers
        pressed.addAll(activeModifiers)
        for ((code, token) in scanCodeToToken) {
            if (InputConstants.isKeyDown(Minecraft.getInstance().window, code)) pressed += token
        }
        return pressed
    }

    private fun updatePressOrder(pressed: Set<String>) {
        pressOrder.retainAll(pressed)
        for (token in pressed) pressOrder.add(token)
    }

    private fun dispatchTriggers(client: Minecraft, triggers: List<HotkeyMatcher.Trigger>): Boolean {
        var cancel = false
        for (trigger in triggers) {
            if (trigger.cancel) cancel = true
            try {
                val command = Spotlight.allCommands().firstOrNull { it.id == trigger.id } ?: continue
                Spotlight.dispatch(command)
            } catch (failure: Exception) {
                notifySpotlight(failure.message ?: "Command failed")
            }
            if (client.gui.screen() != null && trigger.cancel) break
        }
        return cancel
    }

    fun tick() {
        val client = Minecraft.getInstance()
        val pressed = pollPressedKeys()
        updatePressOrder(pressed)
        val inGui = client.gui.screen() != null
        val contextAllowed = client.isWindowActive &&
            client.gui.screen() !is HotkeyCaptureScreen &&
            (inGui || (client.gui.overlay() == null && client.player != null))
        val (triggers, nextMatched) = HotkeyMatcher.evaluate(
            bindings = bindings(),
            pressedKeys = pressed,
            pressOrder = pressOrder.toList(),
            previouslyMatched = matched,
            inGui = inGui,
            contextAllowed = contextAllowed,
        )
        matched = nextMatched
        if (triggers.isNotEmpty()) dispatchTriggers(client, triggers)
    }

    /**
     * Handles `ScreenKeyboardEvents.allowKeyPress` for GUI/ANY hotkeys with `cancel = true`.
     * Returns `true` to allow the screen to handle the event, or `false` to cancel it.
     */
    fun onScreenKeyPress(event: KeyEvent): Boolean {
        val client = Minecraft.getInstance()
        if (!client.isWindowActive || client.gui.screen() is HotkeyCaptureScreen) return true
        val mac = InputQuirks.REPLACE_CTRL_KEY_WITH_CMD_KEY
        val keyToken = HotkeyCapture.keyName(event.key()) ?: return true
        val pressed = pollPressedKeys().toMutableSet()
        pressed.addAll(HotkeyCapture.modifierNames(event.modifiers(), mac))
        pressed.add(keyToken)
        updatePressOrder(pressed)
        val (triggers, nextMatched) = HotkeyMatcher.evaluate(
            bindings = bindings(),
            pressedKeys = pressed,
            pressOrder = pressOrder.toList(),
            previouslyMatched = matched,
            inGui = true,
            contextAllowed = true,
        )
        if (triggers.isEmpty()) return true
        matched = nextMatched
        return !dispatchTriggers(client, triggers)
    }
}
