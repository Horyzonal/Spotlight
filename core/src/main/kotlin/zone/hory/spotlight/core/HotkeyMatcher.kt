package zone.hory.spotlight.core

enum class HotkeyContext(val label: String) {
    INGAME("In-game"),
    GUI("Menu"),
    ANY("Both"),
}

enum class HotkeyAction(val label: String) {
    PRESS("Press"),
    RELEASE("Release"),
    BOTH("Both"),
}

/**
 * Per-hotkey activation rules modeled after MaLiLib's KeybindSettings.
 */
data class HotkeySettings(
    val context: HotkeyContext = HotkeyContext.INGAME,
    val activateOn: HotkeyAction = HotkeyAction.PRESS,
    val allowExtraKeys: Boolean = true,
    val orderSensitive: Boolean = false,
    val exclusive: Boolean = false,
    val cancel: Boolean = false,
) {
    val isDefault: Boolean get() = this == DEFAULT

    fun matchesContext(inGui: Boolean): Boolean = when (context) {
        HotkeyContext.INGAME -> !inGui
        HotkeyContext.GUI -> inGui
        HotkeyContext.ANY -> true
    }

    fun toFlags(): Int =
        (if (allowExtraKeys) FLAG_EXTRA_KEYS else 0) or
            (if (orderSensitive) FLAG_ORDER_SENSITIVE else 0) or
            (if (exclusive) FLAG_EXCLUSIVE else 0) or
            (if (cancel) FLAG_CANCEL else 0)

    companion object {
        private const val FLAG_EXTRA_KEYS = 1
        private const val FLAG_ORDER_SENSITIVE = 2
        private const val FLAG_EXCLUSIVE = 4
        private const val FLAG_CANCEL = 8
        private const val KNOWN_FLAGS = FLAG_EXTRA_KEYS or FLAG_ORDER_SENSITIVE or FLAG_EXCLUSIVE or FLAG_CANCEL

        val DEFAULT = HotkeySettings()

        fun fromEncoded(contextOrdinal: Int, actionOrdinal: Int, flags: Int): HotkeySettings {
            val context = HotkeyContext.entries.getOrNull(contextOrdinal)
                ?: throw IllegalArgumentException("Unknown hotkey context ordinal: $contextOrdinal")
            val action = HotkeyAction.entries.getOrNull(actionOrdinal)
                ?: throw IllegalArgumentException("Unknown hotkey action ordinal: $actionOrdinal")
            require(flags and KNOWN_FLAGS.inv() == 0) { "Unknown hotkey flags: $flags" }
            return HotkeySettings(
                context = context,
                activateOn = action,
                allowExtraKeys = (flags and FLAG_EXTRA_KEYS) != 0,
                orderSensitive = (flags and FLAG_ORDER_SENSITIVE) != 0,
                exclusive = (flags and FLAG_EXCLUSIVE) != 0,
                cancel = (flags and FLAG_CANCEL) != 0,
            )
        }
    }
}

/**
 * Pure, testable hotkey state & matching engine (no Minecraft/LWJGL dependencies).
 *
 * Keys are represented as canonical string tokens: modifiers ("CTRL", "ALT", "SHIFT", "SUPER")
 * and non-modifier key names (matching [CommandSettings.normalizeChord]).
 */
internal object HotkeyMatcher {
    data class Binding(
        val id: String,
        val orderedKeys: List<String>,
        val settings: HotkeySettings,
    ) {
        val keySet: Set<String> = orderedKeys.toSet()
    }

    data class Trigger(val id: String, val cancel: Boolean)

    /**
     * Checks whether [binding] is physically satisfied by [pressedKeys] and [pressOrder].
     * [pressOrder] lists currently held canonical tokens from earliest-pressed to latest-pressed.
     */
    fun isSatisfied(
        binding: Binding,
        pressedKeys: Set<String>,
        pressOrder: List<String>,
    ): Boolean {
        if (binding.orderedKeys.isEmpty()) return false
        if (!pressedKeys.containsAll(binding.keySet)) return false
        if (!binding.settings.allowExtraKeys && pressedKeys.size != binding.keySet.size) return false
        if (binding.settings.orderSensitive && binding.orderedKeys.size > 1) {
            var lastIndex = -1
            for (token in binding.orderedKeys) {
                val index = pressOrder.indexOf(token)
                if (index < 0 || index <= lastIndex) return false
                lastIndex = index
            }
        }
        return true
    }

    /**
     * Returns the bindings to fire for this tick along with the updated matched set.
     *
     * Rules:
     * - Bindings must satisfy [HotkeySettings.matchesContext] for [inGui].
     * - [HotkeyAction.PRESS] fires on false -> true transition.
     * - [HotkeyAction.RELEASE] fires on true -> false transition (only while context still matches).
     * - [HotkeyAction.BOTH] fires on either transition.
     * - [HotkeySettings.exclusive]: if multiple bindings fire on the same tick and any candidate
     *   has `exclusive = true`, bindings whose key set is a strict subset of a larger active
     *   binding are suppressed; if multiple bindings of the same max specificity collide, an
     *   exclusive binding suppresses non-exclusive ones.
     */
    fun evaluate(
        bindings: List<Binding>,
        pressedKeys: Set<String>,
        pressOrder: List<String>,
        previouslyMatched: Set<String>,
        inGui: Boolean,
        contextAllowed: Boolean,
    ): Pair<List<Trigger>, Set<String>> {
        val nextMatched = mutableSetOf<String>()
        val candidates = mutableListOf<Pair<Binding, Boolean>>()

        for (binding in bindings) {
            val active = isSatisfied(binding, pressedKeys, pressOrder)
            if (active) nextMatched += binding.id
            if (!contextAllowed || !binding.settings.matchesContext(inGui)) continue
            val wasActive = binding.id in previouslyMatched
            val shouldFire = when (binding.settings.activateOn) {
                HotkeyAction.PRESS -> active && !wasActive
                HotkeyAction.RELEASE -> !active && wasActive
                HotkeyAction.BOTH -> active != wasActive
            }
            if (shouldFire) candidates += binding to active
        }

        if (candidates.size <= 1) {
            return candidates.map { (b, _) -> Trigger(b.id, b.settings.cancel) } to nextMatched
        }

        // Apply MaLiLib-style exclusivity when multiple bindings transition in the same tick.
        val hasExclusive = candidates.any { (b, _) -> b.settings.exclusive }
        if (!hasExclusive) {
            return candidates.map { (b, _) -> Trigger(b.id, b.settings.cancel) } to nextMatched
        }

        val maxSize = candidates.maxOf { (b, _) -> b.keySet.size }
        val filtered = candidates.filter { (candidate, _) ->
            val supersededByLarger = candidates.any { (other, _) ->
                other.id != candidate.id && other.settings.exclusive &&
                    other.keySet.size > candidate.keySet.size &&
                    other.keySet.containsAll(candidate.keySet)
            }
            if (supersededByLarger) return@filter false
            if (candidate.settings.exclusive) {
                candidate.keySet.size == maxSize || candidates.none { (other, _) ->
                    other.id != candidate.id && other.keySet.containsAll(candidate.keySet) && other.keySet.size > candidate.keySet.size
                }
            } else {
                // Non-exclusive candidate is suppressed if an exclusive candidate also fires at the same or higher specificity.
                candidates.none { (other, _) ->
                    other.id != candidate.id && other.settings.exclusive && other.keySet.size >= candidate.keySet.size
                }
            }
        }
        return filtered.map { (b, _) -> Trigger(b.id, b.settings.cancel) } to nextMatched
    }
}
