package zone.hory.spotlight.core

object ItemNbtSchemaCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val itemId = "mod:quoted\"path\\tail"
        val schema = ItemNbtSchema.components(
            listOf("minecraft:stone", itemId, "minecraft:stone"),
            listOf("minecraft:pig"), listOf("minecraft:stone"),
            listOf("minecraft:sharpness", "mod:enchantment"), listOf("minecraft:speed")
        )
        val expected = """
            custom_name item_name lore custom_data entity_data block_entity_data block_state
            enchantments stored_enchantments attribute_modifiers can_break can_place_on food
            tool dyed_color profile potion_contents container
            bundle_contents charged_projectiles written_book_content writable_book_content fireworks
            firework_explosion banner_patterns trim jukebox_playable damage max_damage max_stack_size
            unbreakable enchantment_glint_override custom_model_data
        """.trimIndent().split(Regex("\\s+")).map { "minecraft:$it" }.toSet()
        check(schema.keys == expected)
        check(NbtCompletion.typeHint("boolean").contains("1b / 0b"))
        check(NbtCompletion.complete("0", 0, schema.getValue("minecraft:enchantment_glint_override")).single().value == "0b")
        check(NbtCompletion.complete("1", 0, schema.getValue("minecraft:enchantment_glint_override")).single().value == "1b")
        val food = schema.getValue("minecraft:food")
        check(NbtCompletion.complete("", 0, food, structures = true).any { it.value == "{" })
        check(NbtCompletion.complete("{}", 0, food, cursor = 1, structures = true).any { it.value == "eat_seconds:" })
        check(NbtCompletion.complete("{can_always_eat:", 0, food, structures = true).map { it.value } == listOf("false", "true", "0b", "1b"))
        check(schema.getValue("minecraft:enchantments").keys.getValue("levels").keys.keys ==
            setOf("minecraft:sharpness", "mod:enchantment"))
        check(schema.getValue("minecraft:custom_name").type == "string")
        check(schema.getValue("minecraft:lore").element!!.type == "string")
        check(schema.getValue("minecraft:custom_model_data").type == "int")
        check(schema.getValue("minecraft:dyed_color").keys.keys == setOf("rgb", "show_in_tooltip"))
        check(schema.getValue("minecraft:attribute_modifiers").keys.keys == setOf("modifiers", "show_in_tooltip"))
        check(listOf("consumable", "equippable", "repairable", "attack_animation", "interact_animation").none { "minecraft:$it" in schema })
        check(schema.getValue("minecraft:stored_enchantments") == schema.getValue("minecraft:enchantments"))
        check(schema.getValue("minecraft:entity_data").keys.getValue("id").choices == listOf("\"minecraft:pig\""))
        check(schema.getValue("minecraft:tool").keys.getValue("rules").element!!
            .keys.getValue("blocks").element!!.choices == listOf("\"minecraft:stone\""))
        check(schema.getValue("minecraft:potion_contents").keys.getValue("custom_effects").element!!
            .keys.getValue("id").choices == listOf("\"minecraft:speed\""))
        val stack = schema.getValue("minecraft:container").element!!.keys.getValue("item")
        check(stack.keys.getValue("id").choices == listOf("\"minecraft:stone\"", "\"mod:quoted\\\"path\\\\tail\""))
        check(schema.getValue("minecraft:bundle_contents").element == stack)
        check(schema.getValue("minecraft:charged_projectiles").element == stack)
        val inner = stack.keys.getValue("components").keys.getValue("minecraft:container")
            .element!!.keys.getValue("item")
        check(inner.keys.getValue("components").keys.isEmpty())
        fun verifyChoices(shape: NbtShape, depth: Int = 0) {
            check(depth < 24)
            check(shape.choices.isEmpty() || shape.type == "string" || shape.type == "boolean")
            if (shape.type == "boolean") check(shape.choices == listOf("false", "true", "0b", "1b"))
            if (shape.type == "string") check(shape.choices.all {
                it.startsWith('"') && it.endsWith('"') && it != "\"\""
            })
            shape.keys.values.forEach { verifyChoices(it, depth + 1) }
            shape.element?.let { verifyChoices(it, depth + 1) }
        }
        schema.values.forEach { verifyChoices(it) }
        val root = NbtShape("compound", schema)
        check(NbtCompletion.complete("{\"minecraft:entity_data\":{id:", 0, root).single().value == "\"minecraft:pig\"")
        check(NbtCompletion.complete("{\"minecraft:enchantments\":{levels:{\"mod:", 0, root).single().value == "\"mod:enchantment\":")
        val observed = NbtShape("compound", mapOf(
            "mod:root" to NbtShape("string"),
            "minecraft:entity_data" to NbtShape("compound", mapOf("mod:field" to NbtShape("long"))),
            "minecraft:bundle_contents" to NbtShape("list", element = NbtShape("compound",
                mapOf("mod:stack" to NbtShape("int"))))
        ))
        val merged = ItemNbtSchema.merge(root, observed)
        check(merged.keys.keys.containsAll(expected + "mod:root"))
        check(merged.keys.getValue("minecraft:entity_data").keys.keys == setOf("id", "mod:field"))
        check(merged.keys.getValue("minecraft:bundle_contents").element!!.keys.keys ==
            setOf("id", "count", "components", "mod:stack"))
        val choices = ItemNbtSchema.merge(
            NbtShape("string", choices = listOf("\"mod:a\"")),
            NbtShape("string", choices = listOf("\"mod:a\"", "\"mod:b\"")))
        check(choices.choices == listOf("\"mod:a\"", "\"mod:b\""))
        check(ItemNbtSchema.merge(NbtShape("int"), NbtShape("string")).type == "int")
        check(ItemNbtSchema.merge(root, root) == root)
        var deep = NbtShape("int")
        repeat(100) { deep = NbtShape("list", element = deep) }
        check(ItemNbtSchema.merge(deep, deep).type == "list")
        val empty = ItemNbtSchema.components(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        check(empty.keys == expected)
        check(empty.getValue("minecraft:enchantments").keys.getValue("levels").keys.isEmpty())
        check(empty.getValue("minecraft:entity_data").keys.getValue("id").choices.isEmpty())
        println("ItemNbtSchemaCheck passed")
    }
}
