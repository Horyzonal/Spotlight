package zone.hory.spotlight.core

internal fun checkSearchOperators() {
    val entries = listOf(
        Entry("minecraft:stone", "Stone", itemId = "minecraft:stone", searchMetadata = listOf("tool:pickaxe", "tier:wooden", "light:0", "stack:64")),
        Entry("minecraft:diamond_ore", "Diamond Ore", itemId = "minecraft:diamond_ore", searchMetadata = listOf("tool:pickaxe", "tier:iron", "light:0", "stack:64")),
        Entry("item:create:brass_ingot", "Brass Ingot", itemId = "create:brass_ingot", searchMetadata = listOf("stack:64")),
        Entry("item:minecraft:apple", "Apple", itemId = "minecraft:apple", searchMetadata = listOf("is:food", "stack:64")),
        Entry("item:minecraft:diamond_sword", "Diamond Sword", itemId = "minecraft:diamond_sword", searchMetadata = listOf("durability:1561", "is:enchanted")),
        Entry("block:minecraft:oak_log", "Oak Log", itemId = "minecraft:oak_log", searchMetadata = listOf("tag:logs", "stack:64")),
    )
    fun search(query: String): List<Entry> {
        val parsed = SearchOperators.parse(query)
        return FuzzyIndex.create(entries, 1).search(parsed.text, limit = entries.size,
            include = { SearchOperators.matches(it, parsed.operators) }, metadata = { it.searchMetadata })
    }
    check(search("!mod:create").single().itemId == "create:brass_ingot")
    check(SearchOperators.parse("mod:create").let { it.operators.isEmpty() && it.text == "mod:create" })
    check(search("!tool:pickaxe tier:iron diamond").single().itemId == "minecraft:diamond_ore")
    check(search("!tag:logs -mod:create").single().itemId == "minecraft:oak_log")
    check(search("!is:food").single().itemId == "minecraft:apple")
    check(search("!durability:>1000").single().itemId == "minecraft:diamond_sword")
    check(search("!stack:16").isEmpty())
    check(SearchOperators.parse("!light:").error != null)
    check(SearchOperators.parse("!light:16").error != null)
    check(SearchOperators.parse("!is:armor").error != null)
    check(SearchOperators.parse("random:thing").text == "random:thing")
}
