package zone.hory.spotlight.core

/** 1.20.1 item tag schema, not data components. Registry choices are supplied by the platform. */
object ItemNbtSchema {
    fun tags(items: List<String>, entities: List<String>, blocks: List<String>, enchantments: List<String>, effects: List<String>): Map<String, NbtShape> {
        val string = NbtShape("string")
        val int = NbtShape("int")
        val byte = NbtShape("byte")
        val short = NbtShape("short")
        val boolean = NbtShape("boolean", choices = listOf("true", "false", "1b", "0b"))
        fun compound(vararg keys: Pair<String, NbtShape>) = NbtShape("compound", keys = mapOf(*keys))
        fun list(element: NbtShape) = NbtShape("list", element = element)
        fun ids(values: List<String>) = string.copy(choices = values)
        val enchantment = list(compound("id" to ids(enchantments), "lvl" to short))
        val effect = compound("Id" to byte.copy(choices = effects), "Amplifier" to byte, "Duration" to int,
            "Ambient" to boolean, "ShowParticles" to boolean, "ShowIcon" to boolean)
        return linkedMapOf(
            "display" to compound("Name" to string, "Lore" to list(string), "color" to int),
            "Damage" to int, "Unbreakable" to boolean, "HideFlags" to int, "CustomModelData" to int,
            "RepairCost" to int, "Enchantments" to enchantment, "StoredEnchantments" to enchantment,
            "CanDestroy" to list(ids(blocks)), "CanPlaceOn" to list(ids(blocks)),
            "AttributeModifiers" to list(compound("AttributeName" to string, "Name" to string,
                "Amount" to NbtShape("double"), "Operation" to int.copy(choices = listOf("0", "1", "2")),
                "UUID" to NbtShape("int_array"), "Slot" to string.copy(choices = listOf("\"mainhand\"", "\"offhand\"", "\"head\"", "\"chest\"", "\"legs\"", "\"feet\"")))),
            "EntityTag" to compound("id" to ids(entities), "CustomName" to string, "Silent" to boolean, "NoAI" to boolean,
                "Invulnerable" to boolean, "Glowing" to boolean),
            "BlockEntityTag" to compound("id" to string, "Items" to list(compound("Slot" to byte,
                "id" to ids(items), "Count" to byte, "tag" to NbtShape("compound")))),
            "Potion" to string, "CustomPotionColor" to int, "CustomPotionEffects" to list(effect),
            "SkullOwner" to compound("Name" to string, "Id" to NbtShape("int_array"),
                "Properties" to compound("textures" to list(compound("Value" to string, "Signature" to string)))),
            "title" to string, "author" to string, "pages" to list(string), "resolved" to boolean,
            "generation" to int, "map" to int, "map_scale_direction" to int,
            "Charged" to boolean, "ChargedProjectiles" to list(compound("id" to ids(items), "Count" to byte, "tag" to NbtShape("compound"))),
            "Fireworks" to compound("Flight" to byte, "Explosions" to list(compound("Type" to byte,
                "Colors" to NbtShape("int_array"), "FadeColors" to NbtShape("int_array"), "Trail" to boolean, "Flicker" to boolean)))
        )
    }

    fun merge(observed: NbtShape, known: NbtShape): NbtShape = known.copy(
        keys = observed.keys + known.keys.mapValues { (key, value) -> observed.keys[key]?.let { merge(it, value) } ?: value },
        element = if (observed.element != null && known.element != null) merge(observed.element, known.element) else known.element ?: observed.element
    )
}
