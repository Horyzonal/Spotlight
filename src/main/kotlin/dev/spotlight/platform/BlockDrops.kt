package dev.spotlight.platform

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import java.util.Random

internal const val BLOCK_DROP_TRIALS = 32
internal data class BlockDropMode(val label: String, val silk: Int = 0, val fortune: Int = 0)
internal val blockDropModes = listOf(BlockDropMode("Normal"), BlockDropMode("Silk Touch I", silk = 1)) +
    (1..3).map { BlockDropMode("Fortune $it", fortune = it) }
internal data class BlockDropCount(val id: String, val min: Int, val max: Int)
internal data class BlockDropSample(val mode: String, val drops: List<BlockDropCount>)
internal data class BlockDropsPreview(val samples: List<BlockDropSample> = emptyList(), val unavailable: String? = null)

/** Bundled data only: never invokes loot functions, server code, world access or shared random sequences. */
internal object BlockDrops {
    fun preview(blockId: String): BlockDropsPreview = try {
        val id = ResourceLocation.tryParse(blockId) ?: error("Invalid block ID")
        check(BuiltInRegistries.BLOCK.containsKey(id)) { "Unknown block: $blockId" }
        val key = BuiltInRegistries.BLOCK.get(id)!!.getLootTable()
        if (key == net.minecraft.world.level.storage.loot.BuiltInLootTables.EMPTY) BlockDropsPreview(blockDropModes.map { BlockDropSample(it.label, emptyList()) })
        else sampleBlockDrops(bundled(key, "loot_tables"), ::bundledPredicate)
    } catch (error: Exception) {
        BlockDropsPreview(unavailable = "Unsupported / unavailable: ${error.message ?: error.javaClass.simpleName}")
    }

    private val vanilla by lazy { net.minecraft.server.packs.VanillaPackResourcesBuilder().pushJarResources().exposeNamespace("minecraft").build() }
    internal fun bundledResource(id: ResourceLocation, directory: String) =
        vanilla.getResource(net.minecraft.server.packs.PackType.SERVER_DATA, ResourceLocation(id.namespace, "$directory/${id.path}.json"))?.get()

    private fun bundledPredicate(id: String) = bundled(ResourceLocation(id), "predicates")
    private fun bundled(id: ResourceLocation, directory: String): JsonElement {
        val stream = bundledResource(id, directory) ?: error("Bundled resource missing: $id")
        return stream.bufferedReader().use {
            val text = it.readText().also { text -> check(text.length <= 262144) { "Resource too large" } }
            JsonParser.parseString(text)
        }
    }
}

private typealias DropRoll = (BlockDropMode, Random) -> Map<String, Int>?
private typealias DropCondition = (BlockDropMode, Random) -> Boolean

internal fun sampleBlockDrops(table: JsonElement, predicate: (String) -> JsonElement): BlockDropsPreview {
    // ponytail: strict static subset; extend only with context-free rules, never execute unknown loot code.
    val compiler = DropCompiler(predicate)
    val root = table.asJsonObject
    compiler.fields(root, "type", "pools", "random_sequence")
    check(root.get("type")?.asString == "minecraft:block") { "Not a block loot table" }
    val pools = root.getAsJsonArray("pools")?.map { compiler.pool(it.asJsonObject) } ?: emptyList()
    return BlockDropsPreview(blockDropModes.map { mode ->
        val trials = (0 until BLOCK_DROP_TRIALS).map { trial ->
            val random = Random(0x53504F54L + trial)
            val total = linkedMapOf<String, Int>()
            pools.forEach { roll -> roll(mode, random)?.forEach { (id, count) ->
                total[id] = ((total[id] ?: 0) + count).also { check(it <= 4096) { "Sample count limit" } }
            } }
            total
        }
        BlockDropSample(mode.label, trials.flatMap { it.keys }.distinct().sorted().map { id ->
            val counts = trials.map { it[id] ?: 0 }
            BlockDropCount(id, counts.min(), counts.max())
        }.filter { it.max > 0 })
    })
}

private class DropCompiler(private val predicate: (String) -> JsonElement) {
    private var nodes = 0
    private fun visit(depth: Int) { check(++nodes <= 512 && depth <= 24) { "Loot complexity limit" } }
    fun fields(obj: JsonObject, vararg allowed: String) {
        check(obj.keySet().all { it in allowed }) { "Unknown fields: ${obj.keySet() - allowed.toSet()}" }
    }
    private fun kind(obj: JsonObject, key: String = "type") = obj.get(key)?.asString?.removePrefix("minecraft:") ?: error("Missing $key")
    private fun number(value: JsonElement): Int {
        val n = value.asDouble
        check(n.isFinite() && n == n.toInt().toDouble() && n in 0.0..4096.0) { "Unsupported count" }
        return n.toInt()
    }
    private fun count(value: JsonElement): (Random) -> Int {
        if (value.isJsonPrimitive) { val n = number(value); return { n } }
        val obj = value.asJsonObject
        fields(obj, "type", "min", "max")
        check(kind(obj) == "uniform") { "Unsupported number provider" }
        val min = number(obj.get("min")); val max = number(obj.get("max"))
        check(min <= max) { "Invalid range" }
        return { min + it.nextInt(max - min + 1) }
    }
    private fun condition(value: JsonElement?, depth: Int): DropCondition {
        visit(depth)
        if (value == null) return { _, _ -> true }
        if (value.isJsonPrimitive) return condition(predicate(value.asString), depth + 1)
        if (value.isJsonArray) {
            val terms = value.asJsonArray.map { condition(it, depth + 1) }
            return { m, r -> terms.all { it(m, r) } }
        }
        val obj = value.asJsonObject.deepCopy()
        obj.remove("condition")?.let { obj.add("type", it) }
        return when (kind(obj)) {
            "survives_explosion" -> { fields(obj, "type"); { _, _ -> true } }
            "inverted" -> {
                fields(obj, "type", "term"); val term = condition(obj.get("term"), depth + 1);
                { m, r -> !term(m, r) }
            }
            "all_of", "any_of" -> {
                fields(obj, "type", "terms")
                val all = kind(obj) == "all_of"
                val terms = obj.getAsJsonArray("terms").map { condition(it, depth + 1) };
                { m, r -> if (all) terms.all { it(m, r) } else terms.any { it(m, r) } }
            }
            "table_bonus" -> {
                fields(obj, "type", "chances", "enchantment")
                check(obj.get("enchantment").asString == "minecraft:fortune") { "Unsupported bonus enchantment" }
                val chances = obj.getAsJsonArray("chances").map { it.asDouble.also { n -> check(n in 0.0..1.0) } }
                check(chances.isNotEmpty());
                { m, r -> r.nextDouble() < chances[minOf(m.fortune, chances.lastIndex)] }
            }
            "match_tool" -> {
                fields(obj, "type", "predicate")
                val tool = obj.getAsJsonObject("predicate"); fields(tool, "enchantments")
                val tests = tool.getAsJsonArray("enchantments").map { element ->
                    val test = element.asJsonObject; fields(test, "enchantment", "levels")
                    val enchantment = test.get("enchantment").asString
                    check(enchantment in listOf("minecraft:silk_touch", "minecraft:fortune")) { "Unsupported tool predicate" }
                    val levels = test.getAsJsonObject("levels"); fields(levels, "min", "max")
                    Triple(enchantment, levels.get("min")?.let(::number) ?: 0, levels.get("max")?.let(::number) ?: 255)
                };
                { m, _ -> tests.all { (id, min, max) -> (if (id == "minecraft:silk_touch") m.silk else m.fortune) in min..max } }
            }
            else -> error("Unsupported condition: ${kind(obj)} (needs additional context)")
        }
    }
    fun pool(obj: JsonObject): DropRoll {
        visit(0); fields(obj, "entries", "rolls", "bonus_rolls", "condition", "conditions")
        check(obj.get("bonus_rolls")?.asDouble?.let { it == 0.0 } != false) { "Unsupported bonus rolls" }
        val rolls = count(obj.get("rolls")); val eligible = condition(obj.get("conditions") ?: obj.get("condition"), 0)
        val entries = obj.getAsJsonArray("entries").map { entry(it.asJsonObject, 0) }
        check(entries.size == 1) { "Weighted pools unsupported" }
        return { m, r ->
            val result = linkedMapOf<String, Int>()
            if (eligible(m, r)) repeat(rolls(r).also { check(it <= 32) { "Roll limit" } }) {
                entries.single()(m, r)?.forEach { (id, n) -> result[id] = ((result[id] ?: 0) + n).also { check(it <= 4096) } }
            }
            result
        }
    }
    private fun entry(obj: JsonObject, depth: Int): DropRoll {
        visit(depth)
        fields(obj, "type", "name", "children", "condition", "conditions", "modifier", "functions")
        val eligible = condition(obj.get("conditions") ?: obj.get("condition"), depth + 1)
        val modifiers = (obj.getAsJsonArray("functions") ?: obj.getAsJsonArray("modifier"))?.map { modifier(it.asJsonObject, depth + 1) } ?: emptyList()
        val roll: DropRoll = when (kind(obj)) {
            "alternatives" -> {
                check(modifiers.isEmpty()) { "Alternative modifiers unsupported" }
                val children = obj.getAsJsonArray("children").map { entry(it.asJsonObject, depth + 1) };
                { m, r -> children.firstNotNullOfOrNull { it(m, r) } }
            }
            "item" -> {
                val id = obj.get("name").asString
                check(ResourceLocation.tryParse(id) != null) { "Invalid drop ID" };
                { m, r -> mapOf(id to modifiers.fold(1) { n, f -> f(n, m, r).also { check(it in 0..4096) { "Count limit" } } }) }
            }
            "empty" -> { _, _ -> emptyMap() }
            else -> error("Unsupported entry: ${kind(obj)}")
        }
        return { m, r -> if (eligible(m, r)) roll(m, r) else null }
    }
    private fun modifier(obj: JsonObject, depth: Int): (Int, BlockDropMode, Random) -> Int {
        visit(depth)
        val obj = obj.deepCopy()
        obj.remove("function")?.let { obj.add("type", it) }
        return when (kind(obj)) {
            "explosion_decay" -> { fields(obj, "type"); { n, _, _ -> n } }
            "set_count" -> {
                fields(obj, "type", "count", "add")
                val value = count(obj.get("count")); val add = obj.get("add")?.asBoolean == true;
                { n, _, r -> value(r) + if (add) n else 0 }
            }
            "apply_bonus" -> {
                fields(obj, "type", "enchantment", "formula")
                check(obj.get("enchantment").asString == "minecraft:fortune" && obj.get("formula").asString == "minecraft:ore_drops") {
                    "Unsupported fortune formula"
                };
                { n, m, r -> if (m.fortune == 0) n else n * (r.nextInt(m.fortune + 2) - 1).coerceAtLeast(0).plus(1) }
            }
            else -> error("Unsupported modifier: ${kind(obj)}")
        }
    }
}
