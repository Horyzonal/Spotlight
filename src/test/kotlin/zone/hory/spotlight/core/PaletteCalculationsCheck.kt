package zone.hory.spotlight.core

/** Standalone check; --native also checks the compiled UtilityData cancellation contract via reflection. */
fun main(args: Array<String>) {
    fun answer(query: String): PaletteCalculations.Answer = checkNotNull(PaletteCalculations.evaluate(query)) { query }
    fun title(query: String, expected: String) = check(answer(query).title == expected) { "$query: ${answer(query)}" }
    title("4 level beacon", "164 mineral blocks")
    title("4-level beacon", "164 mineral blocks")
    title("beacon 4", "164 mineral blocks")
    title("beacon 4 2", "328 mineral blocks")
    title("100 redstone ticks to seconds", "10 seconds")
    title("TIME 100 rt TO SECONDS?", "10 seconds")
    title("20 ticks to redstone ticks", "10 redstone ticks")
    title("1 day to minutes", "20 minutes")
    title("0.5 rt to ticks", "1 game ticks")
    title("2 + 3 * 4", "14")
    check(answer("2 + 3 * 4").copy == "14")
    check(answer("1395 xp").title.startsWith("Level 30 + 0/112"))
    check(answer("xp 1395").copy == answer("1395 xp").copy)
    check(answer("xp level 30").title.contains("1395 points"))
    check(answer("xp between 30 31").title.startsWith("112 points"))
    title("portal 800 64 -800", "nether: x=100.0 y=64 z=-100.0")
    title("portal nether 100 64 -100", "overworld: x=800.0 y=64 z=-800.0")
    title("portal to overworld 100 64 -100", "overworld: x=800.0 y=64 z=-800.0")
    title("portal 100 64 -100 to overworld", "overworld: x=800.0 y=64 z=-800.0")
    check(answer("portal -1 64 -1").copy!!.contains("floored block=-1,64,-1"))
    check(answer("portal overworld 0 64 0; A nether 1 64 0; B nether -1 64 0").copy!!.contains("UNRESOLVED TIE"))
    check(answer("slime 12345 -12 34").title.contains("slime chunk"))
    check(answer("slime 12345 -12 34").copy == UtilityCalculators.calculate("slime", "12345 -12 34"))
    check(answer("coords block -1 -513").copy!!.contains("r.-1.-2.mca"))
    check(answer("block -1 -513").copy == answer("coords block -1 -513").copy)
    check(answer("redstone wire 15 4").title.startsWith("Output=11"))
    check(answer("redstone container 64/64,32/64,0/64").title.contains("signal=8"))
    check(answer("redstone repeater 1,2,3,4").title.contains("20 game ticks"))
    check(answer("armor 20 20 8 0 physical").title.contains("damage=8.0"))
    check(answer("repair material 900 1561 4 3 1").title.startsWith("Estimated cost: 7 levels"))
    check(answer("repair prior 63 0 1").title.contains("too expensive"))
    check(answer("repair prior 63 0 0").title.startsWith("No output"))
    check(answer("repair prior 2147483647 2147483647 2147483647").title.contains("2147483647 levels"))
    for ((id, example) in PaletteCalculations.examples) {
        val result = answer(example)
        check(result.example == null) { "$id: $result" }
        if (id in setOf("map", "brew")) check(result.native?.id == id && result.copy == null)
        else check(!result.copy.isNullOrBlank()) { "$id: $result" }
        check(answer(id).example == example)
    }
    check(answer("map #80A060").native == PaletteCalculations.Request("map", "#80a060"))
    check(answer("brew healing").native == PaletteCalculations.Request("brew", "healing"))
    check(answer("brew minecraft:healing").native?.text == "minecraft:healing")
    check(answer("brew: mod:custom_potion").native?.text == "mod:custom_potion")
    check(answer("brew:healing").native?.text == "healing")
    check(answer("brew:").example == PaletteCalculations.examples.getValue("brew"))
    for (query in listOf("beacon 9", "xp level -1", "xp points 9223372036854775807", "slime 9223372036854775808 0 0", "coords chunk 2147483647 0", "armor 20 20 8 21 physical", "time 1e99 s", "repair prior -1 0 1", "map #80a060 invalid", "brew: @", "1000000000000001 ticks")) {
        val result = answer(query)
        check(result.copy == null && result.example != null) { "$query: $result" }
    }
    for (query in listOf("", "diamond", "beacon base", "xp farm", "portal obsidian", "redstone torch", "block stone", "100 diamonds", "map art", "map 4", "map block", "map #oops", "map #80a", "brew stand", "brew potion stand", "brew block", "brew 4", "brew @", "brew arbitrary_word", "/give", "!", "! 1395 xp", "!mod:minecraft beacon", "/portal 800 64 -800", "x".repeat(32769))) {
        check(PaletteCalculations.evaluate(query) == null) { "Search hijacked: $query" }
    }
    check(answer("calculators").detail.contains("brew splash_potion@long_swiftness"))
    if ("--native" in args) {
        val type = Class.forName("zone.hory.spotlight.platform.UtilityData")
        val instance = type.getField("INSTANCE").get(null)
        val calculate = type.declaredMethods.single { it.name == "calculate" }
        val cancelled: () -> Boolean = { true }
        val done: (Result<String>) -> Unit = { error("Cancelled calculation delivered a callback") }
        for (id in listOf("brew", "map", "repair")) calculate.invoke(instance, id, "unused", cancelled, done)
        val checkpoint = type.declaredMethods.single { it.name == "checkpoint" }.also { it.isAccessible = true }
        checkpoint.invoke(instance, { false })
        val failure = runCatching { checkpoint.invoke(instance, cancelled) }.exceptionOrNull()
        check(failure is java.lang.reflect.InvocationTargetException && failure.cause is java.util.concurrent.CancellationException)
        println("UtilityData cancellation contract passed")
    }
    println("PaletteCalculationsCheck passed")
}
