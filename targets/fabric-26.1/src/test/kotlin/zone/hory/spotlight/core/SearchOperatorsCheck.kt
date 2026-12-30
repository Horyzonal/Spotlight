package zone.hory.spotlight.core

internal fun checkSearchOperators() {
    val entries = listOf(
        Entry("minecraft:stone", "Stone", itemId = "minecraft:stone", searchMetadata = listOf("tool:pickaxe", "tier:wooden", "light:0", "stack:64")),
        Entry("minecraft:diamond_ore", "Diamond Ore", itemId = "minecraft:diamond_ore", searchMetadata = listOf("tool:pickaxe", "tier:iron", "light:0", "stack:64")),
        Entry("item:create:brass_ingot", "Brass Ingot", itemId = "create:brass_ingot", searchMetadata = listOf("stack:64")),
        Entry("item:minecraft:apple", "Apple", itemId = "minecraft:apple", searchMetadata = listOf("is:food", "stack:64")),
        Entry("item:minecraft:diamond_sword", "Diamond Sword", itemId = "minecraft:diamond_sword", searchMetadata = listOf("durability:1561", "is:enchanted")),
        Entry("block:minecraft:oak_log", "Oak Log", itemId = "minecraft:oak_log", searchMetadata = listOf("tag:logs", "stack:64", "tool:axe")),
        Entry("block:example:lamp", "蓝灯", searchMetadata = listOf("tag:example:logs, c:lights/blue", "color:light_blue", "light:15")),
        Entry("item:blue_lamp", "Blue Lamp", itemId = "blue_lamp", searchMetadata = listOf("tag:other:lights/blue", "color:blue", "stack:99")),
        Entry("block:stone_bricks", "Stone Bricks"),
        Entry("item:example:drill", "Drill", searchMetadata = listOf("tier:mythril", "color:sea_green", "durability:2147483647")),
        Entry("spotlight:gamma", "Brightness"),
        Entry("setting:palette_size", "Palette Size"),
        Entry("location:home", "Home", itemId = "home"),
        Entry("entity:minecraft:pig", "Pig", itemId = "minecraft:pig"),
    )
    val index = FuzzyIndex.create(entries, 1)
    fun search(query: String): List<Entry> {
        val parsed = SearchOperators.parse(query)
        check(parsed.error == null) { "$query: ${parsed.error}" }
        return index.search(parsed.text, limit = entries.size,
            include = { SearchOperators.matches(it, parsed.operators) }, metadata = { it.searchMetadata })
    }
    check(search("!mod:create").single().itemId == "create:brass_ingot")
    check(search("!mod:minecraft").map { it.id }.toSet() == setOf(
        "minecraft:stone", "minecraft:diamond_ore", "item:minecraft:apple", "item:minecraft:diamond_sword",
        "block:minecraft:oak_log", "item:blue_lamp", "block:stone_bricks",
    ))
    check(search("!mod:example").size == 2)
    check(search("!mod:spotlight").isEmpty())
    check(search("!tool:axe").single().itemId == "minecraft:oak_log")
    check(search("!-tool:axe tool:pickaxe").size == 2)
    check(search("!tool:pickaxe tier:iron diamond").single().itemId == "minecraft:diamond_ore")
    check(search("!tag:logs -mod:example").single().itemId == "minecraft:oak_log")
    check(search("!tag:example:logs").single().title == "蓝灯")
    check(search("!tag:lights/blue").size == 2)
    check(search("!tag:c:lights/blue light:>=15 -color:blue　蓝灯").single().id == "block:example:lamp")
    check(search("!tag:other:logs").isEmpty())
    check(search("!tag:blue").isEmpty())
    check(search("!color:blue").single().itemId == "blue_lamp")
    check(search("!tier:mythril color:sea_green").single().title == "Drill")
    check(search("!tier:myth").isEmpty())
    check(search("!is:food").single().itemId == "minecraft:apple")
    check(search("!is:enchanted durability:>1000").single().itemId == "minecraft:diamond_sword")
    check(search("!durability:2147483647").single().title == "Drill")
    check(search("!durability:>=0").size == 2)
    check(search("!light:<=0").size == 2)
    val invalid = Entry("item:broken", "Broken", searchMetadata = listOf("light:-1", "stack:100", "durability:1.5"))
    for (query in listOf("!light:<1", "!stack:>99", "!durability:>0")) {
        check(!SearchOperators.matches(invalid, SearchOperators.parse(query).operators))
    }
    check(search("!stack:>0 stack:<99").size == 5)
    check(search("!stack:=99").single().itemId == "blue_lamp")
    check(search("!stack:16").isEmpty())

    for (field in listOf("light", "stack", "durability")) {
        for (value in listOf("", ">=", "-1", "+1", "1.0", "<0.5", "1e2", "==1", "１２", "9".repeat(4096))) {
            check(SearchOperators.parse("!$field:$value").error != null) { field }
        }
    }
    for (query in listOf(
        "!light:16", "!stack:>=100", "!durability:2147483648", "!is:armor", "!tool:ax", "!-tool:",
        "!mod:bad/path", "!mod:x:y", "!mod:石", "!tag:", "!tag::logs", "!tag:c:", "!tag:a:b:c", "!tag:#logs",
        "!mod:create -color:", "!tier:",
    )) check(SearchOperators.parse(query).error != null) { query }

    val plain = "  石  mod:create -tool:axe\tunknown:🪨  "
    for (query in listOf(plain, "mod:create", "random:thing", "!unknown:value  石 ", "!plain")) {
        check(SearchOperators.parse(query) == ParsedSearch(query, emptyList()))
    }
    check(SearchOperators.parse("!") == ParsedSearch("", emptyList()))
    val mixed = "!铁  -MOD:create unknown:🪨 tool:axe -other:x Log"
    check(SearchOperators.parse(mixed).text == "铁 unknown:🪨 -other:x Log")
    check(SearchOperators.withoutFilters(mixed) == "铁 unknown:🪨 -other:x Log")
    check(SearchOperators.withoutFilters("!light: blue -stack:999 tag:c:logs lamp") == "blue lamp")
    check(SearchOperators.withoutFilters("!is:enchanted") == "")
    check(SearchOperators.withoutFilters("!") == "")
    check(SearchOperators.withoutFilters(plain) == plain)

    val stale = SearchOperators.parse("!tool:pickaxe stone")
    var polls = 0
    check(runCatching {
        index.search(stale.text, cancelled = { ++polls >= 2 },
            include = { SearchOperators.matches(it, stale.operators) }, metadata = { it.searchMetadata })
    }.exceptionOrNull() is java.util.concurrent.CancellationException)
}

internal fun benchmarkSearchOperators() {
    val queries = listOf("ore", "!tag:c:ores tool:pickaxe tier:iron stack:>=16 -mod:create ore")
    for (size in listOf(1_000, 10_000)) {
        val entries = List(size) { i ->
            val mod = if (i % 5 == 0) "create" else "minecraft"
            val ore = i % 4 == 0
            val name = if (ore) "Diamond Ore" else "Oak Log"
            val id = "$mod:${if (ore) "diamond_ore" else "oak_log"}_$i"
            val metadata = if (ore) listOf("light:0", "tool:pickaxe", "tier:iron", "stack:64",
                "tag:minecraft:mineable/pickaxe", "tag:minecraft:diamond_ores", "tag:c:ores")
            else listOf("light:0", "tool:axe", "stack:64", "tag:minecraft:mineable/axe", "tag:minecraft:logs")
            Entry("block:$id", "$name $i", id, id, metadata)
        }
        val index = FuzzyIndex.create(entries, 1).step(maxMillis = Long.MAX_VALUE, maxEntries = size)
        check(index.isComplete)
        for (query in queries) for (rounds in listOf(0, 1024)) {
            var checksum = 0
            fun search(): List<Entry> {
                val parsed = SearchOperators.parse(query)
                check(parsed.error == null)
                return index.search(parsed.text, include = { entry ->
                    // Fixed dependent integer work per candidate, including rejected entries.
                    if (rounds != 0) {
                        var x = checksum xor entry.id.hashCode()
                        repeat(rounds) { x = Integer.rotateLeft(x * 31 + 17, 7) }
                        checksum = x
                    }
                    SearchOperators.matches(entry, parsed.operators)
                }, metadata = { it.searchMetadata })
            }
            val expected = search()
            check(expected.size == 60)
            repeat(4) { check(search() == expected) }
            val times = List(9) {
                val start = System.nanoTime()
                val result = search()
                val elapsed = System.nanoTime() - start
                check(result == expected)
                elapsed
            }.sorted()
            println("size=$size query='$query' rounds=$rounds medianMs=${times[4] / 1e6} checksum=$checksum")
        }
    }
}
