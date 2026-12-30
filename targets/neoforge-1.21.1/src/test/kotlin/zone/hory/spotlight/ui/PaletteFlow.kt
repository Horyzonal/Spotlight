package zone.hory.spotlight.ui

fun main() {
    SelectorModelCheck.main(emptyArray())
    val loaded = mapOf("mod" to listOf("create", "minecraft"), "tag" to listOf("example:rocks/smooth"), "tier" to listOf("iron"))
    fun complete(text: String) = completeSearchOperator(text, text.length, loaded)?.first
    check(complete("!mo") == "!mod:")
    check(complete("!-mod:cr") == "!-mod:create ")
    check(complete("!stone -tag:rocks") == "!stone -tag:example:rocks/smooth ")
    check(complete("!tier:w") == null && complete("!co") == null)
    check(complete("!tier:i") == "!tier:iron " && complete("mod:c") == null)
    check(completeSearchOperator("!mod:crbad stone", 7, loaded) == ("!mod:create stone" to 12))
    check(completeSearchOperator("!mod:c", 0, loaded) == null)
    val cache = PaletteCandidates()
    val commands = listOf(
        zone.hory.spotlight.platform.SpotlightCommand("one", "One", execute = {}),
        zone.hory.spotlight.platform.SpotlightCommand("two", "Two", input = zone.hory.spotlight.platform.CommandInput.ITEM, execute = {}),
    )
    val items = listOf(zone.hory.spotlight.core.Entry("item:stone", "Stone", itemId = "stone"),
        zone.hory.spotlight.core.Entry("item:dirt", "Dirt", itemId = "dirt"))
    // Reopening and returning to a blank query must produce rows without a worker/tick/input event.
    repeat(3) {
        val initial = checkNotNull(blankPaletteResults("", false, items, emptySet(), emptyList()))
        check(initial == items && initial.isNotEmpty())
        check(blankPaletteResults(" ", false, items, setOf(items[1].id), emptyList())?.first() == items[1])
        check(blankPaletteResults("d", false, items, emptySet(), emptyList()) == null)
        check(blankPaletteResults("", true, items, emptySet(), emptyList()) == null)
        check(blankPaletteResults("", false, items, emptySet(), emptyList()) == initial)
    }
    val context = Any()
    val aliases = mutableMapOf("one" to "first")
    val hotkeys = mutableMapOf<String, String>()
    var builds = 0
    fun entry(command: zone.hory.spotlight.platform.SpotlightCommand): zone.hory.spotlight.core.Entry {
        builds++
        return zone.hory.spotlight.core.Entry(command.id, aliases[command.id] ?: command.title, hotkeys[command.id].orEmpty())
    }
    fun update(connection: Any = context, ids: Set<String>? = setOf("stone"), commandList: List<zone.hory.spotlight.platform.SpotlightCommand> = commands) =
        cache.update(commandList, items, aliases, hotkeys, ids, connection, context, context)
    update()
    val root = cache.root(false, ::entry)
    val withSettings = cache.root(true, ::entry)
    val actions = cache.actions(::entry)
    val picker = cache.items()
    check(builds == 2 && root.map { it.id } == listOf("one", "two", "item:stone", "item:dirt"))
    check(withSettings == root + searchableSettings && actions.map { it.id } == listOf("two") && picker == listOf(items[0]))
    update()
    check(cache.root(false, ::entry) === root && cache.root(true, ::entry) === withSettings &&
        cache.actions(::entry) === actions && cache.items() === picker && builds == 2)
    aliases["one"] = "changed"
    update()
    check(cache.root(false, ::entry).first().title == "changed" && builds == 4)
    hotkeys["one"] = "CTRL+A"
    update()
    check(cache.root(false, ::entry).first().detail == "CTRL+A" && builds == 6)
    update(ids = setOf("dirt"))
    check(cache.items() == listOf(items[1]))
    update(connection = Any())
    check(cache.root(false, ::entry) !== root && builds == 8)
    update(commandList = commands.toList())
    cache.root(false, ::entry)
    check(builds == 10)
    cache.update(commands, items, aliases, hotkeys, setOf("stone"), context, Any(), context)
    cache.root(false, ::entry)
    check(builds == 12)
    cache.update(commands, items, aliases, hotkeys, setOf("stone"), context, context, Any())
    cache.root(false, ::entry)
    check(builds == 14)
    cache.update(commands, items.toList(), aliases, hotkeys, null, context, context, context)
    check(cache.items() == items)
    cache.root(false, ::entry)
    check(builds == 16)
    check(searchableSettings.map { it.id }.toSet().size == searchableSettings.size)
    check(zone.hory.spotlight.core.Fuzzy.search("reduce animation", searchableSettings).first().id == "setting:animations")
    check(zone.hory.spotlight.core.Fuzzy.search("hotkey", searchableSettings).first().id == "setting:hotkey")
    check(recommendations(PaletteStage.ROOT, "", false, false, false).isEmpty())
    check(recommendations(PaletteStage.ROOT, "", true, true, true) == setOf("enchants", "unbreakable", "banner_editor"))
    check(recommendations(PaletteStage.ROOT, " ", true, false, true) == setOf("banner_editor"))
    check(recommendations(PaletteStage.ROOT, "", true, false, false, targetedBlock = true, targetedEntity = true).isEmpty())
    check(recommendations(PaletteStage.ROOT, "sword", true, true, true).isEmpty())
    check(recommendations(PaletteStage.ITEMS, "", true, true, true).isEmpty())
    val ranked = rankRecommendations(listOf("blocked", "normal", "blocked-rec", "rec", "normal2"),
        { it.endsWith("rec") }, { it.startsWith("blocked") })
    check(ranked == listOf("rec", "normal", "normal2", "blocked-rec", "blocked"))
    val itemFirst = PaletteFlow()
    itemFirst.state.query = "stone"
    itemFirst.chooseItem("minecraft:stone", false)
    check(itemFirst.state.stage == PaletteStage.ACTIONS)
    itemFirst.chooseCommand("test:give", true, true)
    check(itemFirst.state.stage == PaletteStage.QUANTITY && itemFirst.state.query == "")
    check(itemFirst.back() && itemFirst.state.itemId == "minecraft:stone")
    check(itemFirst.back() && itemFirst.state.query == "stone")
    check(!itemFirst.back())
    val flow = PaletteFlow()
    flow.chooseCommand("test:give", true, true)
    flow.chooseItem("minecraft:stone", true)
    check(flow.state.stage == PaletteStage.QUANTITY)
    check(flow.back() && flow.state.stage == PaletteStage.ITEMS && flow.state.itemId == null)
    for (stage in listOf(PaletteStage.NUMBER, PaletteStage.ENTITY, PaletteStage.BLOCK, PaletteStage.LOCATION)) {
        flow.start(stage, "test:input")
        check(flow.state.stage == stage && flow.state.itemId == null)
        check(flow.back())
    }
    check(parseGive("/give") == GiveArguments("@s", "", ""))
    check(parseGive("/give stone 32") == GiveArguments("@s", "stone", "32"))
    check(parseGive("/give\tstone 32") == GiveArguments("@s", "stone", "32"))
    check(parseGive("/giveaway stone") == null)
    check(parseGive("/give Alex stone 8") == GiveArguments("Alex", "stone", "8"))
    check(parseGive("/give stone 2147483648") == GiveArguments("@s", "stone", "2147483648"))
    check(parseGive("/give stone -1") == GiveArguments("@s", "stone", "-1"))
    check(parseGive("/give @p stone 0") == GiveArguments("@p", "stone", "0"))
    check(parseGive("/give @p stone[minecraft:custom_name='\"Named stone\"'] 2") == null)
    check(parseGive("/give stone[minecraft:custom_data={foo:1}] 2") == null)
    val give = requireNotNull(parseGive("/give @a[name=\"A B\"] minecraft:stone 64"))
    flow.startGive(give)
    flow.chooseItem("minecraft:stone", true)
    check(flow.state.give?.target == "@a[name=\"A B\"]" && flow.state.query == "64")
    check(flow.back() && flow.state.give == give)
    check(parseGive("/give @a[name=\"unfinished]") == null)
    check(parseGive("/give Alex stone 2 extra") == null)
    check(parseGive("/time set day") == null)
    println("Palette routing and /give parser checks passed")
}
