package zone.hory.spotlight.core

/** Advisory form descriptions. Loaded component codecs decide whether a draft is valid. */
object ComponentMenus {
    private val text = NbtShape("string")
    private val integer = NbtShape("int")
    private val number = NbtShape("float")
    private val boolean = NbtShape("boolean", choices = listOf("false", "true"))
    private fun record(vararg fields: Pair<String, NbtShape>) = NbtShape("compound", keys = linkedMapOf(*fields))
    private fun list(element: NbtShape) = NbtShape("list", element = element)
    private fun choice(vararg values: String) = text.copy(choices = values.map(::quote))
    private fun quote(value: String) = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
    private val color = choice("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black")
    private val point = record("dimension" to text, "pos" to NbtShape("int_array", choices = listOf("[I;0,0,0]")))
    private val stack = record("id" to text, "count" to integer, "components" to record())
    private val effect = record("id" to text, "duration" to integer, "amplifier" to integer,
        "ambient" to boolean, "show_particles" to boolean, "show_icon" to boolean)
    private val explosion = record("shape" to choice("small_ball", "large_ball", "star", "creeper", "burst"),
        "colors" to NbtShape("int_array"), "fade_colors" to NbtShape("int_array"), "has_trail" to boolean, "has_twinkle" to boolean)
    private val lines = list(text).copy(choices = listOf("[\"\",\"\",\"\",\"\"]"))
    private val sign = record("messages" to lines, "filtered_messages" to lines, "color" to color, "has_glowing_text" to boolean)

    private val menus: Map<String, NbtShape> = buildMap {
        put("custom_data", record())
        put("block_state", record().copy(element = text))
        put("debug_stick_state", record().copy(element = text))
        put("map_decorations", record().copy(element = record("type" to text, "x" to NbtShape("double"), "z" to NbtShape("double"), "rotation" to number)))
        for (id in listOf("custom_name", "item_name", "item_model", "tooltip_style", "note_block_sound", "break_sound", "damage_type", "instrument", "provides_trim_material", "provides_banner_patterns", "provides_pottery_pattern")) put(id, text)
        put("lore", list(text))
        put("rarity", choice("common", "uncommon", "rare", "epic"))
        for (id in listOf("max_stack_size", "max_damage", "damage", "repair_cost", "enchantable", "map_id", "map_color", "dyed_color", "ominous_bottle_amplifier", "additional_trade_cost")) put(id, integer)
        for (id in listOf("minimum_attack_charge", "potion_duration_scale")) put(id, number)
        put("enchantment_glint_override", boolean)
        for (id in listOf("unbreakable", "glider", "fire_resistant", "hide_tooltip", "hide_additional_tooltip", "waxed", "intangible_projectile", "creative_slot_lock")) put(id, record())
        put("tooltip_display", record("hide_tooltip" to boolean, "hidden_components" to list(text)))
        put("custom_model_data", record("floats" to list(number), "flags" to list(boolean), "strings" to list(text), "colors" to list(integer)))
        put("enchantments", record().copy(element = integer))
        put("stored_enchantments", record().copy(element = integer))
        put("attribute_modifiers", list(record("type" to text, "id" to text, "amount" to NbtShape("double"), "operation" to choice("add_value", "add_multiplied_base", "add_multiplied_total"), "slot" to choice("any", "mainhand", "offhand", "hand", "feet", "legs", "chest", "head", "armor", "body", "saddle"))))
        put("food", record("nutrition" to integer, "saturation" to number, "can_always_eat" to boolean))
        val consumeEffect = record("type" to choice("minecraft:apply_effects", "minecraft:remove_effects", "minecraft:clear_all_effects", "minecraft:teleport_randomly", "minecraft:play_sound"),
            "effects" to list(effect), "probability" to number, "diameter" to number, "sound" to text)
        put("consumable", record("consume_seconds" to number, "animation" to choice("none", "eat", "drink", "block", "bow", "spear", "crossbow", "spyglass", "toot_horn", "brush", "bundle"),
            "sound" to text, "has_consume_particles" to boolean, "on_consume_effects" to list(consumeEffect)))
        put("use_effects", record("can_sprint" to boolean, "speed_multiplier" to number, "interact_vibrations" to boolean))
        put("use_remainder", stack)
        put("use_cooldown", record("seconds" to number, "cooldown_group" to text))
        put("death_protection", record("death_effects" to list(consumeEffect)))
        put("repairable", record("items" to list(text)))
        put("equippable", record("slot" to choice("head", "chest", "legs", "feet", "body", "mainhand", "offhand", "saddle"), "equip_sound" to text, "asset_id" to text,
            "camera_overlay" to text, "allowed_entities" to list(text), "dispensable" to boolean, "swappable" to boolean, "damage_on_hurt" to boolean,
            "equip_on_interact" to boolean, "can_be_sheared" to boolean, "shearing_sound" to text))
        put("damage_resistant", record("types" to text))
        val predicate = record("blocks" to list(text), "state" to record(), "nbt" to record())
        put("can_break", record("predicates" to list(predicate)))
        put("can_place_on", record("predicates" to list(predicate)))
        put("tool", record("rules" to list(record("blocks" to list(text), "speed" to number, "correct_for_drops" to boolean)), "default_mining_speed" to number, "damage_per_block" to integer, "can_destroy_blocks_in_creative" to boolean))
        put("weapon", record("item_damage_per_attack" to integer, "disable_blocking_for_seconds" to number))
        put("attack_range", record("min_reach" to number, "max_reach" to number, "min_creative_reach" to number, "max_creative_reach" to number, "hitbox_margin" to number, "mob_factor" to number))
        put("blocks_attacks", record("block_delay_seconds" to number, "disable_cooldown_scale" to number,
            "damage_reductions" to list(record("horizontal_blocking_angle" to number, "type" to text, "base" to number, "factor" to number)),
            "item_damage" to record("threshold" to number, "base" to number, "factor" to number), "bypassed_by" to text, "block_sound" to text, "disabled_sound" to text))
        put("piercing_weapon", record("deals_knockback" to boolean, "dismounts" to boolean, "sound" to text, "hit_sound" to text))
        put("kinetic_weapon", record("contact_cooldown_ticks" to integer, "delay_ticks" to integer, "damage_multiplier" to number, "forward_movement" to number, "sound" to text, "hit_sound" to text,
            "dismount_conditions" to record("max_duration_ticks" to integer, "min_speed" to number, "min_relative_speed" to number),
            "knockback_conditions" to record("max_duration_ticks" to integer, "min_speed" to number, "min_relative_speed" to number),
            "damage_conditions" to record("max_duration_ticks" to integer, "min_speed" to number, "min_relative_speed" to number)))
        for (id in listOf("attack_animation", "interact_animation", "swing_animation")) put(id, record("type" to text, "duration" to integer))
        put("block_transformer", text)
        put("dispense_behavior", text)
        put("villager_food", record("nutrition" to integer))
        put("compostable", record("layers" to integer))
        put("cooking_fuel", record("burn_time" to integer, "speed_multiplier" to number))
        put("brewing_fuel", record("uses" to integer, "speed_multiplier" to number))
        put("mob_visibility", record("targeting_entity_types" to list(text), "visibility" to number))
        put("container", list(record("slot" to integer, "item" to stack)))
        for (id in listOf("bundle_contents", "charged_projectiles")) put(id, list(stack))
        put("container_loot", record("loot_table" to text, "seed" to NbtShape("long")))
        put("lock", record("components" to record(), "predicates" to record()))
        put("sulfur_cube_content", stack)
        put("potion_contents", record("potion" to text, "custom_color" to integer, "custom_name" to text, "custom_effects" to list(effect)))
        put("suspicious_stew_effects", list(record("id" to text, "duration" to integer)))
        val page = record("raw" to text, "filtered" to text)
        put("writable_book_content", record("pages" to list(page)))
        put("written_book_content", record("title" to page, "author" to text, "generation" to integer, "pages" to list(page), "resolved" to boolean))
        put("map_post_processing", choice("lock", "scale"))
        put("firework_explosion", explosion)
        put("fireworks", record("flight_duration" to integer, "explosions" to list(explosion)))
        for (id in listOf("entity_data", "block_entity_data", "bucket_entity_data")) put(id, record("id" to text))
        put("bees", list(record("entity_data" to record("id" to text), "ticks_in_hive" to integer, "min_ticks_in_hive" to integer)))
        put("pot_decorations", list(text).copy(choices = listOf(List(4) { quote("minecraft:brick") }.joinToString(",", "[", "]"))))
        put("sign_text_front", sign)
        put("sign_text_back", sign)
        put("banner_patterns", list(record("pattern" to text, "color" to color)))
        put("trim", record("material" to text, "pattern" to text))
        put("profile", record("name" to text, "id" to NbtShape("int_array", choices = listOf("[I;0,0,0,0]")), "properties" to list(record("name" to text, "value" to text, "signature" to text))))
        put("jukebox_playable", text)
        put("recipes", list(text))
        put("lodestone_tracker", record("target" to point, "tracked" to boolean))
        for (id in listOf("base_color", "dye", "cushion/color", "wolf/collar", "cat/collar", "sheep/color", "shulker/color", "tropical_fish/base_color", "tropical_fish/pattern_color")) put(id, color)
        for (id in listOf("villager/variant", "wolf/variant", "wolf/sound_variant", "pig/variant", "pig/sound_variant", "cow/variant", "cow/sound_variant", "chicken/variant", "chicken/sound_variant", "cat/variant", "cat/sound_variant", "frog/variant", "painting/variant", "zombie_nautilus/variant")) put(id, text)
        put("fox/variant", choice("red", "snow"))
        put("salmon/size", choice("small", "medium", "large"))
        put("parrot/variant", choice("red_blue", "blue", "green", "yellow_blue", "gray"))
        put("tropical_fish/pattern", choice("kob", "sunstreak", "snooper", "dasher", "brinely", "spotty", "flopper", "stripey", "glitter", "blockfish", "betty", "clayfish"))
        put("mooshroom/variant", choice("red", "brown"))
        put("rabbit/variant", choice("brown", "white", "black", "white_splotched", "gold", "salt", "evil"))
        put("horse/variant", choice("white", "creamy", "chestnut", "brown", "black", "gray", "dark_brown"))
        put("llama/variant", choice("creamy", "white", "brown", "gray"))
        put("axolotl/variant", choice("lucy", "wild", "gold", "cyan", "blue"))
    }

    fun registry(id: String, path: List<String>): String? {
        val component = id.removePrefix("minecraft:")
        val field = path.lastOrNull().orEmpty()
        val parent = path.dropLast(1).lastOrNull().orEmpty()
        if (path.isEmpty()) return when {
            component.endsWith("/sound_variant") -> component.replace("/", "_")
            component.endsWith("/variant") && component in setOf("villager/variant", "wolf/variant", "pig/variant", "cow/variant", "chicken/variant", "cat/variant", "frog/variant", "painting/variant", "zombie_nautilus/variant") -> component.replace("/", "_")
            component in setOf("note_block_sound", "break_sound") -> "sound_event"
            component == "damage_type" -> "damage_type"
            component == "instrument" -> "instrument"
            component == "jukebox_playable" -> "jukebox_song"
            component == "block_transformer" -> "block_transformer"
            component == "dispense_behavior" -> "dispense_behavior"
            component == "provides_trim_material" -> "trim_material"
            component == "provides_pottery_pattern" -> "pottery_pattern"
            else -> null
        }
        return when {
            field in setOf("sound", "equip_sound", "shearing_sound", "block_sound", "disabled_sound", "hit_sound") -> "sound_event"
            field == "potion" -> "potion"
            field == "song" -> "jukebox_song"
            component == "trim" && field == "material" -> "trim_material"
            component == "trim" && field == "pattern" -> "trim_pattern"
            component == "banner_patterns" && field == "pattern" -> "banner_pattern"
            field in setOf("blocks", "block") || parent == "blocks" -> "block"
            field == "items" || parent == "items" || component == "pot_decorations" -> "item"
            field == "allowed_entities" || parent == "allowed_entities" -> "entity_type"
            field == "dimension" -> "dimension"
            component == "map_decorations" && field == "type" -> "map_decoration_type"
            field == "loot_table" -> "loot_table"
            component == "attribute_modifiers" && field in setOf("type", "AttributeName") -> "attribute"
            component in setOf("enchantments", "stored_enchantments", "Enchantments", "StoredEnchantments") && field == "id" -> "enchantment"
            component == "recipes" -> "recipe"
            field == "id" && component in setOf("entity_data", "bucket_entity_data", "bees", "EntityTag") -> "entity_type"
            field == "id" && component == "BlockEntityTag" -> "block_entity_type"
            component == "tooltip_display" && (field == "hidden_components" || parent == "hidden_components") -> "data_component_type"
            component == "sulfur_cube_content" && field == "id" -> "item"
            field == "targeting_entity_types" || parent == "targeting_entity_types" -> "entity_type"
            field == "id" && component == "block_entity_data" -> "block_entity_type"
            field == "id" && ("effects" in path || "custom_effects" in path || component == "suspicious_stew_effects") -> "mob_effect"
            component in setOf("consumable", "death_protection") && parent == "effects" -> "mob_effect"
            field == "id" && (component in setOf("use_remainder", "container", "bundle_contents", "charged_projectiles", "Items", "BlockEntityTag", "ChargedProjectiles") || "item" in path) -> "item"
            else -> null
        }
    }

    fun tagRegistry(id: String, path: List<String>): String? {
        val component = id.removePrefix("minecraft:")
        val field = path.lastOrNull()
        return when {
            component == "repairable" && path == listOf("items") -> "item"
            component == "equippable" && path == listOf("allowed_entities") -> "entity_type"
            component == "mob_visibility" && path == listOf("targeting_entity_types") -> "entity_type"
            component in setOf("can_break", "can_place_on", "tool") && field == "blocks" -> "block"
            component == "damage_resistant" && path == listOf("types") -> "damage_type"
            component == "blocks_attacks" && (path == listOf("bypassed_by") || field == "type") -> "damage_type"
            component == "provides_banner_patterns" && path.isEmpty() -> "banner_pattern"
            else -> null
        }
    }

    /** Only collections have insert/remove controls. Record fields always belong to the form. */
    fun listAction(id: String, path: List<String>): String? = when (path.lastOrNull() ?: id.removePrefix("minecraft:")) {
        "rules" -> "Add rule"
        "blocks", "CanDestroy", "CanPlaceOn" -> "Add block"
        "items", "Items" -> "Add item"
        "predicates" -> "Add predicate"
        "attribute_modifiers", "modifiers", "AttributeModifiers" -> "Add modifier"
        "damage_reductions" -> "Add reduction"
        "allowed_entities", "targeting_entity_types" -> "Add entity type"
        "hidden_components" -> "Hide component"
        "on_consume_effects", "death_effects", "effects", "custom_effects", "suspicious_stew_effects", "CustomPotionEffects" -> "Add effect"
        "Enchantments", "StoredEnchantments" -> "Add enchantment"
        "lore", "Lore" -> "Add line"
        "pages" -> "Add page"
        "properties", "textures" -> "Add property"
        "explosions", "Explosions" -> "Add explosion"
        "colors", "fade_colors", "Colors", "FadeColors" -> "Add color"
        "floats" -> "Add number"
        "strings" -> "Add string"
        "flags" -> "Add flag"
        "bees" -> "Add bee"
        "banner_patterns" -> "Add pattern"
        "recipes" -> "Add recipe"
        "charged_projectiles", "ChargedProjectiles" -> "Add projectile"
        "container", "bundle_contents" -> "Add item"
        else -> null
    }

    fun initialField(key: String, shape: NbtShape): String = when {
        shape.type == "int_array" && key in listOf("UUID", "Id") -> "[I;0,0,0,0]"
        else -> initial(shape)
    }

    fun mapAction(id: String, path: List<String>): String? = if (path.isNotEmpty()) null else when (id) {
        "minecraft:map_decorations" -> "Add decoration"
        "minecraft:debug_stick_state" -> "Add block"
        else -> null
    }

    fun mapRegistry(id: String, path: List<String>): String? = when (id.removePrefix("minecraft:")) {
        "enchantments", "stored_enchantments" -> if (path.isEmpty() || path == listOf("levels")) "enchantment" else null
        "debug_stick_state", "block_state" -> null
        else -> null
    }

    fun consumeEffect(type: String): NbtShape? = when (type.takeIf { it.startsWith("minecraft:") }?.removePrefix("minecraft:")) {
        "apply_effects" -> record("type" to choice("minecraft:apply_effects"), "effects" to list(effect), "probability" to number)
        "remove_effects" -> record("type" to choice("minecraft:remove_effects"), "effects" to list(text))
        "clear_all_effects" -> record("type" to choice("minecraft:clear_all_effects"))
        "teleport_randomly" -> record("type" to choice("minecraft:teleport_randomly"), "diameter" to number)
        "play_sound" -> record("type" to choice("minecraft:play_sound"), "sound" to text)
        else -> null
    }

    fun ids(): Set<String> = menus.keys.mapTo(linkedSetOf()) { "minecraft:$it" }
    fun shape(id: String): NbtShape? = if (id.startsWith("minecraft:")) menus[id.removePrefix("minecraft:")] else null

    fun combine(native: NbtShape?, advisory: NbtShape?): NbtShape? {
        if (native == null || native.type == "tag") return advisory ?: native
        if (advisory == null) return native
        if (native.type != advisory.type && !(native.type == "byte" && advisory.type == "boolean")) return native
        return native.copy(
            type = if (native.type == "byte" && advisory.type == "boolean") "boolean" else native.type,
            keys = (advisory.keys.keys + native.keys.keys).associateWith { key -> combine(native.keys[key], advisory.keys[key])!! },
            element = combine(native.element, advisory.element),
            choices = if (native.choices.isNotEmpty()) native.choices else advisory.choices,
        )
    }

    fun at(shape: NbtShape?, path: List<String>): NbtShape? {
        var current = shape
        for (segment in path) current = if (current?.type in listOf("list", "byte_array", "int_array", "long_array")) current?.element else current?.keys?.get(segment) ?: current?.element
        return current
    }

    fun initial(shape: NbtShape, depth: Int = 0): String {
        require(depth <= 32) { "Component form is too deep" }
        return shape.choices.firstOrNull() ?: when (shape.type) {
            "boolean" -> "false"
            "byte" -> "0b"
            "short" -> "0s"
            "int" -> "0"
            "long" -> "0L"
            "float" -> "0f"
            "double" -> "0d"
            "compound" -> shape.keys.entries.take(1).joinToString(",", "{", "}") { (key, value) -> quote(key) + ":" + initial(value, depth + 1) }
            "list" -> "[]"
            "byte_array", "byte array" -> "[B;]"
            "int_array", "int array" -> "[I;]"
            "long_array", "long array" -> "[L;]"
            else -> "\"\""
        }
    }
}
