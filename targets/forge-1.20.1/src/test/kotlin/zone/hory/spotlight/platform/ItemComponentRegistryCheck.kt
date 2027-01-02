package zone.hory.spotlight.platform

object ItemComponentRegistryCheck {
    @JvmStatic fun main(args: Array<String>) {
        val draft = ItemNbtEditor.ItemComponentDraft { error("Registry queries must not decode a stack") }
        check(draft.componentIds().isEmpty()) { "1.20.1 has no native data component registry" }
        for (id in listOf("minecraft:food", "minecraft:consumable", "minecraft:item_model", "minecraft:custom_data",
            "minecraft:unbreakable", "minecraft:container", "minecraft:bundle_contents", "minecraft:charged_projectiles",
            "Unbreakable", "CustomModelData", "Count", "mod:runtime_only")) {
            check(!draft.componentEditable(id)) { "Fabricated editable component: $id" }
        }
        check(!draft.supportsConsumable() && !draft.supportsItemModel())
        val session = ItemNbtEditor.Session::class.java
        val string = String::class.java
        val signatures: Map<String, Array<Class<*>>> = mapOf(
            "componentIds" to emptyArray(),
            "componentEditable" to arrayOf(string),
            "componentValue" to arrayOf(string, string),
            "withComponent" to arrayOf(string, string, string),
            "withoutComponent" to arrayOf(string, string),
            "supportsConsumable" to emptyArray(),
            "consumableFields" to arrayOf(string),
            "withConsumable" to arrayOf(string, Map::class.java),
            "supportsItemModel" to emptyArray(),
            "itemModel" to arrayOf(string),
            "withItemModel" to arrayOf(string, string),
        )
        for ((name, parameters) in signatures) session.getDeclaredMethod(name, *parameters)
        println("ItemComponentRegistryCheck passed: no native component registry; modern forms unsupported; legacy raw NBT available; Session signatures present")
    }
}
