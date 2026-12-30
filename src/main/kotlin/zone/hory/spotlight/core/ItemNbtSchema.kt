package zone.hory.spotlight.core

/** Advisory modern component shapes, not version-specific codec validation. */
object ItemNbtSchema {
    private fun quoted(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun components(
        itemIds: List<String>,
        entityIds: List<String>,
        blockIds: List<String>,
        enchantmentIds: List<String>,
        effectIds: List<String>
    ): Map<String, NbtShape> {
        val string = NbtShape("string")
        val int = NbtShape("int")
        val float = NbtShape("float")
        val bool = NbtShape("boolean", choices = listOf("false", "true", "0b", "1b"))
        fun compound(vararg keys: Pair<String, NbtShape>) = NbtShape("compound", linkedMapOf(*keys))
        fun list(element: NbtShape) = NbtShape("list", element = element)
        fun ids(values: List<String>) = NbtShape("string", choices = values.distinct().map(::quoted))
        val items = ids(itemIds)
        val entities = ids(entityIds)
        val blocks = ids(blockIds)
        val effects = ids(effectIds)
        val enchantments = NbtShape("compound", enchantmentIds.distinct().associateWith { int })
        val text = compound("text" to string, "translate" to string, "color" to string,
            "bold" to bool, "italic" to bool, "underlined" to bool,
            "strikethrough" to bool, "obfuscated" to bool)
        val predicate = compound("blocks" to list(blocks), "state" to compound(), "nbt" to compound())
        val effect = compound("id" to effects, "amplifier" to int, "duration" to int,
            "ambient" to bool, "show_particles" to bool, "show_icon" to bool)
        val explosion = compound("shape" to string, "colors" to NbtShape("int_array"),
            "fade_colors" to NbtShape("int_array"), "has_trail" to bool, "has_twinkle" to bool)
        val page = compound("raw" to string, "filtered" to string)
        val base = linkedMapOf(
            "minecraft:custom_name" to text,
            "minecraft:item_name" to text,
            "minecraft:lore" to list(text),
            "minecraft:custom_data" to compound(),
            "minecraft:entity_data" to compound("id" to entities),
            "minecraft:block_entity_data" to compound("id" to string),
            "minecraft:block_state" to compound(),
            "minecraft:enchantments" to enchantments,
            "minecraft:stored_enchantments" to enchantments,
            "minecraft:attribute_modifiers" to list(compound(
                "type" to string, "id" to string, "amount" to NbtShape("double"),
                "operation" to string, "slot" to string)),
            "minecraft:can_break" to compound("predicates" to list(predicate)),
            "minecraft:can_place_on" to compound("predicates" to list(predicate)),
            "minecraft:food" to compound("nutrition" to int, "saturation" to float, "can_always_eat" to bool),
            "minecraft:consumable" to compound(
                "consume_seconds" to float, "animation" to string, "sound" to string,
                "has_consume_particles" to bool, "on_consume_effects" to list(compound(
                    "type" to string, "effects" to list(effect), "probability" to float,
                    "effect" to effects, "diameter" to float, "sound" to string))),
            "minecraft:tool" to compound("rules" to list(compound(
                "blocks" to list(blocks), "speed" to float, "correct_for_drops" to bool)),
                "default_mining_speed" to float, "damage_per_block" to int,
                "can_destroy_blocks_in_creative" to bool),
            "minecraft:equippable" to compound(
                "slot" to string, "equip_sound" to string, "asset_id" to string,
                "camera_overlay" to string, "allowed_entities" to list(entities),
                "dispensable" to bool, "swappable" to bool, "damage_on_hurt" to bool,
                "equip_on_interact" to bool, "can_be_sheared" to bool, "shearing_sound" to string),
            "minecraft:repairable" to compound("items" to list(items)),
            "minecraft:dyed_color" to int,
            "minecraft:profile" to compound("name" to string, "id" to NbtShape("int_array"),
                "properties" to list(compound("name" to string, "value" to string, "signature" to string))),
            "minecraft:potion_contents" to compound("potion" to string, "custom_color" to int,
                "custom_effects" to list(effect), "custom_name" to string),
            "minecraft:written_book_content" to compound("title" to page, "author" to string,
                "generation" to int, "pages" to list(compound("raw" to text, "filtered" to text)),
                "resolved" to bool),
            "minecraft:writable_book_content" to compound("pages" to list(page)),
            "minecraft:fireworks" to compound("flight_duration" to int, "explosions" to list(explosion)),
            "minecraft:firework_explosion" to explosion,
            "minecraft:banner_patterns" to list(compound("pattern" to string, "color" to string)),
            "minecraft:trim" to compound("material" to string, "pattern" to string),
            "minecraft:jukebox_playable" to compound("song" to string),
            "minecraft:damage" to int,
            "minecraft:max_damage" to int,
            "minecraft:max_stack_size" to int,
            "minecraft:unbreakable" to compound(),
            "minecraft:enchantment_glint_override" to bool,
            "minecraft:custom_model_data" to compound("floats" to list(float), "flags" to list(bool),
                "strings" to list(string), "colors" to list(int))
        )
        fun nested(depth: Int): Map<String, NbtShape> {
            // ponytail: two nested ItemStacks; increase this bound for deeper advisory completion.
            val stack = compound("id" to items, "count" to int,
                "components" to NbtShape("compound", if (depth > 0) nested(depth - 1) else emptyMap()))
            return base + mapOf(
                "minecraft:container" to list(compound("slot" to int, "item" to stack)),
                "minecraft:bundle_contents" to list(stack),
                "minecraft:charged_projectiles" to list(stack)
            )
        }
        return nested(1)
    }

    /** Left type wins codec disagreements; observed keys and choices from both sides survive. */
    fun merge(left: NbtShape, right: NbtShape): NbtShape = merge(left, right, 32)

    private fun merge(left: NbtShape, right: NbtShape, remaining: Int): NbtShape {
        val keys = LinkedHashMap(left.keys)
        for ((key, value) in right.keys) {
            val previous = keys[key]
            // ponytail: stop recursive merging after 32 edges; keep the right subtree at the ceiling.
            keys[key] = if (previous != null && remaining > 0) merge(previous, value, remaining - 1) else value
        }
        val element = when {
            left.element == null -> right.element
            right.element == null -> left.element
            remaining == 0 -> right.element
            else -> merge(left.element, right.element, remaining - 1)
        }
        return NbtShape(left.type, keys, element, (left.choices + right.choices).distinct())
    }
}
