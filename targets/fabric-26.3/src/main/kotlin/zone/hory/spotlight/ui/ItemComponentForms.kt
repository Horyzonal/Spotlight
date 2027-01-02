package zone.hory.spotlight.ui

import zone.hory.spotlight.core.NbtEditorNode
import zone.hory.spotlight.core.NbtEditorTree

/** Structural editing only. Native codecs remain responsible for component semantics. */
internal object ItemComponentForms {
    enum class Type(val initial: String) {
        BYTE("0b"), SHORT("0s"), INT("0"), LONG("0L"), FLOAT("0f"), DOUBLE("0d"),
        STRING("\"\""), BOOLEAN("false"), COMPOUND("{}"), LIST("[]"),
        BYTE_ARRAY("[B;]"), INT_ARRAY("[I;]"), LONG_ARRAY("[L;]")
    }

    fun quote(value: String): String = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    fun text(value: String): String {
        val trimmed = value.trim()
        if (trimmed.firstOrNull() !in listOf('\'', '"')) return trimmed
        val result = StringBuilder()
        var escaped = false
        for (c in trimmed.substring(1, trimmed.length - 1)) {
            if (escaped) { result.append(c); escaped = false }
            else if (c == '\\') escaped = true else result.append(c)
        }
        return result.toString()
    }

    fun scalar(type: String, input: String): String {
        val value = input.trim()
        val encoded = when (type) {
            "string" -> quote(input)
            "resource_id" -> {
                require(Regex("(?:[a-z0-9_.-]+:)?[a-z0-9/._-]+").matches(value)) { "Invalid resource ID" }
                quote(value)
            }
            "boolean" -> { require(value in listOf("true", "false")) { "Choose true or false" }; value }
            "byte" -> value.toByte().toString() + "b"
            "short" -> value.toShort().toString() + "s"
            "int" -> value.toInt().toString()
            "long" -> value.toLong().toString() + "L"
            "float" -> value.toFloat().also { require(it.isFinite()) { "Number must be finite" } }.toString() + "f"
            "double" -> value.toDouble().also { require(it.isFinite()) { "Number must be finite" } }.toString() + "d"
            else -> throw IllegalArgumentException("Use Advanced for $type")
        }
        NbtEditorTree.parse(encoded)
        return encoded
    }

    fun componentOverride(text: String, id: String): String? {
        val aliases = if (id.startsWith("minecraft:")) listOf(id, id.removePrefix("minecraft:")) else listOf(id)
        val nodes = NbtEditorTree.parse(text)
        val node = aliases.firstNotNullOfOrNull { key -> nodes.firstOrNull { it.path == listOf("components", key) } } ?: return null
        return text.substring(node.start, node.end)
    }

    fun creationCandidates(id: String): List<String> = when (id.takeIf { it.startsWith("minecraft:") }?.removePrefix("minecraft:")) {
        "custom_data", "block_state", "potion_contents", "map_decorations" -> listOf("{}")
        "unbreakable", "glider", "intangible_projectile" -> listOf("{}")
        "enchantments", "stored_enchantments" -> listOf("{}", "{levels:{}}")
        "lore", "container", "bundle_contents", "charged_projectiles", "recipes", "banner_patterns", "suspicious_stew_effects" -> listOf("[]")
        "damage", "repair_cost", "map_id", "ominous_bottle_amplifier" -> listOf("0")
        "dyed_color" -> listOf("0", "{rgb:0}")
        "custom_model_data" -> listOf("0", "{}")
        "max_damage", "max_stack_size" -> listOf("1")
        "enchantment_glint_override" -> listOf("false")
        "rarity" -> listOf("\"common\"")
        "food" -> listOf("{nutrition:1,saturation:0f}")
        "consumable" -> listOf("{}")
        "use_cooldown" -> listOf("{seconds:1f}")
        "writable_book_content" -> listOf("{pages:[]}")
        "written_book_content" -> listOf("{title:\"\",author:\"\",pages:[]}")
        "fireworks" -> listOf("{flight_duration:1,explosions:[]}")
        "custom_name", "item_name" -> listOf("\"\"", "{text:\"\"}")
        else -> emptyList()
    }

    fun checkSemanticNumber(id: String, path: List<String>, encoded: String) {
        val field = path.lastOrNull() ?: id.removePrefix("minecraft:")
        val number = encoded.trimEnd('b', 's', 'L', 'l', 'f', 'F', 'd', 'D').toDoubleOrNull() ?: return
        if (id in listOf("minecraft:damage", "minecraft:repair_cost", "minecraft:food", "minecraft:consumable", "minecraft:use_cooldown", "minecraft:potion_contents", "minecraft:suspicious_stew_effects")) {
            if (field in listOf("damage", "repair_cost", "nutrition", "saturation", "consume_seconds", "seconds", "duration", "amplifier", "diameter")) require(number >= 0) { "$field must be non-negative" }
            if (field == "probability") require(number in 0.0..1.0) { "Probability must be from 0 to 1" }
        }
        if (path.isEmpty() && id == "minecraft:max_damage") require(number > 0) { "Maximum durability must be positive" }
        if (path.isEmpty() && id == "minecraft:max_stack_size") require(number in 1.0..99.0) { "Maximum stack count must be from 1 to 99" }
    }

    fun fieldLabel(id: String, path: List<String>): String = when (path.lastOrNull() ?: id.removePrefix("minecraft:")) {
        "consume_seconds", "seconds", "block_delay_seconds", "disable_blocking_for_seconds" -> "seconds"
        "duration" -> when {
            id == "minecraft:suspicious_stew_effects" || "custom_effects" in path || "effects" in path -> "ticks · 20 = 1 second"
            id in listOf("minecraft:attack_animation", "minecraft:interact_animation", "minecraft:swing_animation") -> "ticks"
            else -> "native duration"
        }
        "contact_cooldown_ticks", "delay_ticks", "max_duration_ticks", "ticks_in_hive", "min_ticks_in_hive" -> "ticks · 20 = 1 second"
        "probability" -> "0–1 · 1 = always"
        "damage" -> "durability used"
        "max_damage" -> "maximum durability"
        "max_stack_size" -> "count, 1–99"
        "repair_cost" -> "prior-work penalty; not the final anvil cost"
        "nutrition" -> "hunger points · 2 = 1 hunger icon"
        "amplifier" -> "zero-based · 0 = level I"
        "rgb", "dyed_color", "custom_color", "map_color" -> "RGB, 0–16777215"
        "min_reach", "max_reach", "min_creative_reach", "max_creative_reach", "hitbox_margin", "diameter" -> "blocks"
        "horizontal_blocking_angle", "rotation" -> "degrees"
        "flight_duration" -> "flight modifier; not seconds"
        "seed" -> "loot seed; contents are generated by the server"
        "generation" -> "0 original · 1 copy · 2 copy of copy · 3 tattered"
        "resolved" -> "whether book text has already been resolved"
        else -> ""
    }

    fun children(value: String): List<NbtEditorNode> = NbtEditorTree.parse(value).filter { it.path.size == 1 }

    fun replace(value: String, node: NbtEditorNode, replacement: String): String =
        NbtEditorTree.replace(value, node, replacement)

    private fun rebuild(value: String, entries: List<Pair<String, String>>): String {
        val root = NbtEditorTree.parse(value).first()
        val result = if (root.type == "compound") entries.joinToString(",", "{", "}") { (key, item) -> "${quote(key)}:$item" }
        else {
            require(root.container) { "Select a compound or list" }
            val prefix = when (root.type) { "byte_array" -> "[B;"; "int_array" -> "[I;"; "long_array" -> "[L;"; else -> "[" }
            entries.joinToString(",", prefix, "]") { it.second }
        }
        NbtEditorTree.parse(result)
        return result
    }

    private fun entries(value: String) = children(value).map { it.label to value.substring(it.start, it.end) }

    fun add(value: String, key: String, type: Type): String {
        val root = NbtEditorTree.parse(value).first()
        val entries = entries(value)
        require(root.container) { "Select a compound or list" }
        if (root.type == "compound") {
            require(key.isNotEmpty()) { "Enter a field name" }
            require(entries.none { it.first == key }) { "Field already exists" }
        }
        return rebuild(value, entries + (key to type.initial))
    }

    fun put(value: String, key: String, encoded: String): String {
        require(NbtEditorTree.parse(value).first().type == "compound") { "Select a compound" }
        NbtEditorTree.parse(encoded)
        val node = children(value).singleOrNull { it.label == key }
        if (node != null) return replace(value, node, encoded)
        return rebuild(value, entries(value) + (key to encoded))
    }

    fun remove(value: String, index: Int): String {
        val entries = entries(value).toMutableList()
        require(index in entries.indices) { "Entry no longer exists" }
        entries.removeAt(index)
        return rebuild(value, entries)
    }

    fun move(value: String, index: Int, offset: Int): String {
        require(NbtEditorTree.parse(value).first().type != "compound") { "Only lists have ordered entries" }
        val entries = entries(value).toMutableList()
        require(index in entries.indices && index + offset in entries.indices) { "Cannot move entry further" }
        entries.add(index + offset, entries.removeAt(index))
        return rebuild(value, entries)
    }
}

internal enum class ItemComponentAction { SET, REMOVE, RESET }

internal fun componentActionDraft(
    action: ItemComponentAction, initial: String, id: String, value: String,
    set: (String, String, String?) -> String, remove: (String, String) -> String,
    editable: Boolean = true,
): String {
    require(editable) { "Runtime-only component has no persistent native codec" }
    return when (action) {
        ItemComponentAction.SET -> set(initial, id, value)
        ItemComponentAction.REMOVE -> remove(initial, id)
        ItemComponentAction.RESET -> set(initial, id, null)
    }
}

internal fun requireCurrentComponentDraft(expected: String, current: String) {
    require(expected == current) { "Draft changed while this editor was open; reopen it before saving" }
}
