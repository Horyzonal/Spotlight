package zone.hory.spotlight.platform

import com.google.gson.JsonParser

/** Run main with the Minecraft client jar + its libraries; no world or game bootstrap required. */
object BlockDropsCheck {
    @JvmStatic fun main(args: Array<String>) {
        fun resource(path: String) = requireNotNull(BlockDrops.bundledResource(net.minecraft.resources.ResourceLocation("minecraft", path.substringAfter("/")), path.substringBefore("/"))).bufferedReader().use {
            JsonParser.parseReader(it)
        }
        fun sample(block: String) = sampleBlockDrops(resource("loot_tables/blocks/$block")) { id ->
            resource("predicates/${id.removePrefix("minecraft:")}")
        }
        val diamond = sample("diamond_ore")
        check(diamond == sample("diamond_ore"))
        check(diamond.samples.size == 5 && BLOCK_DROP_TRIALS == 32)
        check(diamond.samples[0].drops.single() == BlockDropCount("minecraft:diamond", 1, 1))
        check(diamond.samples[1].drops.single() == BlockDropCount("minecraft:diamond_ore", 1, 1))
        diamond.samples.drop(2).forEachIndexed { index, mode ->
            val drop = mode.drops.single()
            check(drop.id == "minecraft:diamond" && drop.min >= 1 && drop.max <= index + 3)
        }
        check(sample("gravel").samples.last().drops.single() == BlockDropCount("minecraft:flint", 1, 1))
        check(sample("lapis_ore").samples.first().drops.single().let { it.min >= 4 && it.max <= 9 })
        fun rejects(json: String) = check(runCatching {
            sampleBlockDrops(JsonParser.parseString(json)) { error("Unknown predicate") }
        }.isFailure)
        rejects("""{"type":"minecraft:block","pools":[{"rolls":1,"entries":[{"type":"minecraft:dynamic","name":"minecraft:contents"}]}]}""")
        rejects("""{"type":"minecraft:block","pools":[{"rolls":1,"entries":[{"type":"minecraft:item","name":"minecraft:stone","condition":{"type":"minecraft:location_check"}}]}]}""")
        rejects("""{"type":"minecraft:block","pools":[{"rolls":33,"entries":[{"type":"minecraft:item","name":"minecraft:stone"}]}]}""")
        rejects("""{"type":"minecraft:block","pools":[],"unknown":true}""")
        println("BlockDropsCheck passed")
    }
}
