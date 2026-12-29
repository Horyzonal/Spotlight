package zone.hory.spotlight.core

import kotlin.math.abs

/** Run main with assertions enabled; --native additionally checks the Minecraft jar via reflection. */
fun main(args: Array<String>) {
    val u = UtilityCalculators
    fun rejects(action: () -> Unit) { check(runCatching(action).isFailure) { "Invalid input accepted" } }
    fun near(actual: Double, expected: Double) { check(abs(actual - expected) < 1e-9) { "$actual != $expected" } }
    check(u.coordinates("block", -1, -513).contains("r.-1.-2.mca"))
    check(u.coordinates("block", -1, -513).contains("local block=15; local chunk=31"))
    check(u.coordinates("chunk", -1, 0).contains("block=-16..-1"))
    check(u.coordinates("region", -1, 0).contains("block=-512..-1"))
    check(u.coordinates("block", Int.MIN_VALUE, Int.MAX_VALUE).contains("r.-4194304.4194303.mca"))
    rejects { u.coordinates("chunk", Int.MAX_VALUE, 0) }
    rejects { u.coordinates("region", 0, Int.MIN_VALUE) }
    check(u.time("1", "day").contains("tick=24000\nrt=12000\ns=1200"))
    check(u.time("0.5", "rt").startsWith("tick=1\n"))
    check(u.time("1000000000000000", "tick").startsWith("tick=1000000000000000"))
    for (bad in listOf("NaN", "Infinity", "-1", "1e99", "0.0000000001", "1".repeat(33))) rejects { u.time(bad, "tick") }
    rejects { u.time("1000000000000001", "tick") }
    rejects { u.time("1", "unknown") }

    val source = UtilityCalculators.Portal("source", "overworld", -1, 64, -1)
    fun p(name: String, x: Int, y: Int, z: Int) = UtilityCalculators.Portal(name, "nether", x, y, z)
    val portals = listOf(p("farY", -1, 100, -1), p("near", -2, 64, -1), p("edge", 15, 64, 15), p("outside", 16, 64, -1))
    val candidates = u.portalCandidates(source, portals)
    check(candidates.map { it.portal.name } == listOf("near", "edge", "farY"))
    check(candidates.first().distanceSquared == 1L)
    val tied = u.portalCandidates(source, listOf(p("high", -1, 65, -1), p("low", -1, 63, -1)))
    check(tied.first().portal.name == "low")
    val reverse = UtilityCalculators.Portal("reverse", "nether", -1, 64, -1)
    val edge = UtilityCalculators.Portal("edge", "overworld", 120, 64, -8)
    check(u.portalCandidates(reverse, listOf(edge)).single().distanceSquared == 16384L)
    check(u.calculate("portal", "overworld -1 64 -1").contains("floored block=-1,64,-1"))
    check(u.calculate("portal", "overworld 0 64 0; A nether 1 64 0; B nether -1 64 0").contains("UNRESOLVED TIE"))
    rejects { u.calculate("portal", "overworld 0 64 0;") }
    rejects { u.calculate("portal", "end 0 64 0") }
    rejects { u.calculate("portal", "nether 30000000 64 0") }
    rejects { u.calculate("portal", "overworld 0 64 0; A nether 0 64 0; A nether 1 64 0") }
    check(u.beacon(4, 1).contains("164 mineral blocks"))
    check(u.beacon(4, 1).contains("1476 ingots/gems"))
    check(u.beacon(4, 1_000_000).contains("1476000000 ingots/gems"))
    rejects { u.beacon(5, 1) }

    val totals = mapOf(0 to 0L, 1 to 7L, 15 to 315L, 16 to 352L, 17 to 394L, 30 to 1395L, 31 to 1507L, 32 to 1628L, 100 to 30970L)
    for ((level, points) in totals) { check(u.xpAtLevel(level) == points); check(u.levelAtXp(points) == level) }
    for (level in 0..1000) {
        check(u.xpAtLevel(level + 1) - u.xpAtLevel(level) == u.xpToNext(level))
        check(u.levelAtXp(u.xpAtLevel(level + 1) - 1) == level)
    }
    check(u.levelAtXp(u.xpAtLevel(u.MAX_LEVEL)) == u.MAX_LEVEL)
    rejects { u.xpAtLevel(-1) }; rejects { u.levelAtXp(Long.MAX_VALUE) }
    check(u.repair(3, 7, 2).total == 12)
    check(u.repair(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE).total == Int.MAX_VALUE)
    check(u.repair(Int.MAX_VALUE, Int.MAX_VALUE, 0).prior == 4294967294L)
    val repair = u.materialRepair(900, 1561, 4, 3, 1)
    check(repair.consumed == 3 && repair.repaired == 900 && repair.total == 7)
    check(u.materialRepair(1, 3, 1, 0, 0).consumed == 0)
    check(u.materialRepair(0, 100, 1, 0, 0).repaired == 0)
    for (estimate in listOf(
        u.materialRepair(0, 100, 1, 63, 0),
        u.materialRepair(50, 100, 0, 63, 0),
        u.materialRepair(1, 3, 1, 63, 0),
        u.repair(63, 0, 0),
        u.repair(Int.MAX_VALUE, Int.MAX_VALUE, 0),
    )) check(estimate.total == 0 && estimate.consumed == 0 && estimate.repaired == 0)
    check(u.repair(63, 0, 1).total == 64)
    check(u.materialRepair(1, 100, 1, 63, 0).total == 64)
    rejects { u.materialRepair(101, 100, 1, 0, 0) }; rejects { u.repair(-1, 0, 0) }

    check(u.colorDistance(0, 0xFFFFFF) == 195075)
    check(u.colorDistance(0x123456, 0x123456) == 0)
    check(u.wire(15, 15) == 0 && u.wire(15, 0) == 15)
    check(u.comparator(9, 9, false) == 9 && u.comparator(8, 9, false) == 0)
    check(u.comparator(10, 9, true) == 1 && u.comparator(8, 9, true) == 0)
    check(u.container(listOf(0 to 64)) == 0)
    check(u.container(listOf(64 to 64, 1 to 1)) == 15)
    check(u.container(listOf(64 to 64, 32 to 64, 0 to 64)) == 8)
    rejects { u.container(listOf(65 to 64)) }; rejects { u.container(emptyList()) }; rejects { u.wire(16, 0) }
    check(u.calculate("redstone", "repeater 1,2,3,4").contains("20 game ticks"))
    near(u.armor(20.0, 20.0, 8.0, 0.0, "physical"), 8.0)
    near(u.armor(20.0, 20.0, 8.0, 20.0, "physical"), 1.6)
    near(u.armor(20.0, 20.0, 8.0, 20.0, "bypass"), 4.0)
    near(u.armor(20.0, 20.0, 8.0, 20.0, "bypass_all"), 20.0)
    near(u.armor(0.0, 0.0, 0.0, 0.0, "physical"), 0.0)
    rejects { u.armor(Double.NaN, 0.0, 0.0, 0.0, "physical") }
    rejects { u.calculate("armor", "20 20 8 21 physical") }
    rejects { u.calculate("armor", "20 20 8 0 magic") }
    rejects { u.calculate("slime", "9223372036854775808 0 0") }
    rejects { u.calculate("xp", "between 30 20") }
    rejects { u.calculate("coords", "block 1.5 0") }
    rejects { u.calculate("redstone", "container 1/0") }
    rejects { u.calculate("time", "1 tick extra") }
    rejects { u.calculate("coords", "0".repeat(32769)) }
    for (tool in u.tools.filter { it.id !in listOf("map", "repair", "brew") }) check(u.calculate(tool.id, tool.example).isNotBlank())

    if ("--native" in args) {
        val native = Class.forName("net.minecraft.world.level.levelgen.WorldgenRandom").getMethod("seedSlimeChunk", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        val nextInt = Class.forName("net.minecraft.util.RandomSource").getMethod("nextInt", Int::class.javaPrimitiveType)
        for (seed in listOf(0L, 12345L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            for (x in listOf(0, -1, 46341, -1875000, Int.MIN_VALUE, Int.MAX_VALUE)) {
                for (z in listOf(0, 1, -46341, 1875000, Int.MIN_VALUE, Int.MAX_VALUE)) {
                    val random = native.invoke(null, x, z, seed, 987234911L)
                    check(u.slime(seed, x, z) == (nextInt.invoke(random, 10) == 0)) { "Native slime mismatch: $seed $x $z" }
                }
            }
        }
        println("Native slime parity: 180 boundary cases passed")
        // Optional adapters: add compiled main classes to the classpath to exercise local native data.
        if (runCatching { Class.forName("zone.hory.spotlight.platform.UtilityData") }.isSuccess) {
            Class.forName("net.minecraft.SharedConstants").getMethod("tryDetectVersion").invoke(null)
            Class.forName("net.minecraft.server.Bootstrap").getMethod("bootStrap").invoke(null)
            val lookup = Class.forName("net.minecraft.data.registries.VanillaRegistries").getMethod("createWorldLookup").invoke(null)
            val initializers = Class.forName("net.minecraft.core.registries.BuiltInRegistries").getField("DATA_COMPONENT_INITIALIZERS").get(null)
            val pending = initializers.javaClass.getMethod("build", Class.forName("net.minecraft.core.HolderLookup\$Provider")).invoke(initializers, lookup) as List<*>
            pending.forEach { it!!.javaClass.getMethod("apply").also { method -> method.isAccessible = true }.invoke(it) }
            val adapter = Class.forName("zone.hory.spotlight.platform.UtilityData")
            val instance = adapter.getField("INSTANCE").get(null)
            fun method(name: String) = adapter.declaredMethods.single { it.name == name }.also { it.isAccessible = true }
            for (shade in listOf("base", "low", "normal", "high", "lowest")) {
                check((method("mapColors").invoke(instance, "#808080 4 $shade") as String).contains("minecraft:"))
            }
            rejects { method("mapColors").invoke(instance, "#808080 65 base") }
            rejects { method("mapColors").invoke(instance, "#GGGGGG") }
            check((method("repair").invoke(instance, "material 900 1561 4 3 1") as String).contains("estimated level cost=7"))
            check((method("repair").invoke(instance, "prior 2147483647 2147483647 2147483647") as String).contains("Next prior-work penalty=2147483647"))
            rejects { method("repair").invoke(instance, "prior -1 0 0") }
            for (input in listOf("material 0 100 1 63 0", "prior 63 0 0", "material 50 100 0 63 0", "material 1 3 1 63 0", "prior 2147483647 2147483647 0")) {
                val output = method("repair").invoke(instance, input) as String
                check(output.contains("No-op: no output; estimated level cost=0")) { output }
                check(output.contains("penalties unchanged")) { output }
                check(!output.contains("Next prior-work penalty") && !output.contains("too expensive")) { output }
            }
            check((method("repair").invoke(instance, "material 1 100 1 63 0") as String).contains("Next prior-work penalty=127"))
            val builder = Class.forName("net.minecraft.server.packs.VanillaPackResourcesBuilder").getConstructor().newInstance()
            builder.javaClass.getMethod("pushJarResources").invoke(builder)
            builder.javaClass.getMethod("exposeNamespace", Array<String>::class.java).invoke(builder, arrayOf("minecraft") as Any)
            val component = Class.forName("net.minecraft.network.chat.Component").getMethod("literal", String::class.java).invoke(null, "vanilla")
            val source = Class.forName("net.minecraft.server.packs.repository.PackSource").getField("BUILT_IN").get(null)
            val locationType = Class.forName("net.minecraft.server.packs.PackLocationInfo")
            val location = locationType.constructors.single().newInstance("utility-check-vanilla", component, source, java.util.Optional.empty<Any>())
            val vanilla = builder.javaClass.getMethod("build", locationType).invoke(builder, location)
            val pack = vanilla.javaClass.getMethod("fullResources").invoke(vanilla)
            val index = Class.forName("zone.hory.spotlight.platform.LocalRecipeIndex")
            val loaded = index.getMethod("load", List::class.java).invoke(index.getField("INSTANCE").get(null), listOf(pack))
            for (target in listOf("healing", "splash_potion@long_swiftness", "lingering_potion@strong_harming", "water", "weakness", "strong_turtle_master", "oozing", "wind_charged", "weaving", "infested")) {
                val stack = method("brewingTarget").invoke(instance, target)
                val output = method("brewingPath").invoke(instance, loaded, stack) as String
                check(!output.contains("No path")) { output }
                println("Native brewing path passed: $target")
            }
            val unavailable = method("brewingPath").invoke(instance, loaded, method("brewingTarget").invoke(instance, "luck")) as String
            check(unavailable.contains("No path"))
            rejects { method("brewingTarget").invoke(instance, "not_a_potion") }
            println("Native map / repair adapters passed")
        }
    }
    println("UtilityCalculatorsCheck passed")
}
