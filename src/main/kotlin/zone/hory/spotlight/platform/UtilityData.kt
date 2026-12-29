package zone.hory.spotlight.platform

import zone.hory.spotlight.core.UtilityCalculators
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderSet
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.world.inventory.AnvilMenu
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.alchemy.PotionContents
import net.minecraft.world.item.alchemy.Potions
import net.minecraft.world.item.crafting.BrewingInput
import net.minecraft.world.item.crafting.BrewingRecipe
import net.minecraft.world.item.crafting.Ingredient
import net.minecraft.world.item.crafting.PotionIngredient
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.material.MapColor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

internal object UtilityData {
    /** cancelled may run on a worker; callers must use thread-safe state there. Cancellation is silent. */
    fun calculate(id: String, text: String, cancelled: () -> Boolean = { false }, done: (Result<String>) -> Unit) {
        if (cancelled()) return
        if (text.length > 32768) { done(Result.failure(IllegalArgumentException("Input limit: 32768 characters"))); return }
        if (id != "brew") {
            done(runCatching {
                when (id) {
                    "map" -> mapColors(text)
                    "repair" -> repair(text)
                    else -> UtilityCalculators.calculate(id, text)
                }
            })
            return
        }
        val client = Minecraft.getInstance()
        val target = runCatching { brewingTarget(text) }
        if (target.isFailure) { done(Result.failure(target.exceptionOrNull()!!)); return }
        val packs = runCatching { LocalRecipeIndex.packs(client) }
        if (packs.isFailure) { done(Result.failure(packs.exceptionOrNull()!!)); return }
        CompletableFuture.supplyAsync {
            checkpoint(cancelled)
            LocalRecipeIndex.load(packs.getOrThrow()).also { checkpoint(cancelled) }
        }.whenComplete { loaded, error ->
            if (cancelled()) return@whenComplete
            client.execute {
                if (cancelled()) return@execute
                val output = runCatching {
                    if (error != null) throw IllegalStateException("Local brewing data unavailable: ${error.cause?.message ?: error.message}")
                    brewingPathCancellable(loaded, target.getOrThrow(), cancelled)
                }
                if (!cancelled() && output.exceptionOrNull() !is CancellationException) done(output)
            }
        }
    }

    private fun mapColors(text: String): String {
        val a = UtilityCalculators.tokens(text)
        require(a.size in 1..3 && a[0].matches(Regex("#[0-9a-fA-F]{6}"))) { "Use #RRGGBB [count 1..64] [base|low|normal|high|lowest]" }
        val target = a[0].drop(1).toInt(16)
        val count = a.getOrNull(1)?.let { UtilityCalculators.integer(it, 1, 64) } ?: 10
        val shade = a.getOrNull(2) ?: "base"
        val brightness = when (shade) {
            "base" -> null
            "low" -> MapColor.Brightness.LOW
            "normal" -> MapColor.Brightness.NORMAL
            "high" -> MapColor.Brightness.HIGH
            "lowest" -> MapColor.Brightness.LOWEST
            else -> error("Shade: base, low, normal, high, lowest")
        }
        data class Color(val id: String, val rgb: Int, val mapId: Int, val distance: Int)
        val unsupported = mutableListOf<String>()
        val colors = BuiltInRegistries.BLOCK.mapNotNull { block ->
            val id = BuiltInRegistries.BLOCK.getKey(block).toString()
            try {
                val color = block.defaultBlockState().getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                if (color == MapColor.NONE) null else {
                    val rgb = if (brightness == null) color.col else color.calculateARGBColor(brightness) and 0xFFFFFF
                    Color(id, rgb, color.id, UtilityCalculators.colorDistance(target, rgb))
                }
            } catch (failure: RuntimeException) { unsupported += "$id: ${failure.message}"; null }
        }.sortedWith(compareBy({ it.distance }, { it.id }))
        return colors.take(count).joinToString("\n") { "${it.id}: #%06X; MapColor=%d; RGB distance²=%d".format(java.util.Locale.ROOT, it.rgb, it.mapId, it.distance) } +
            "\nNative MapColor from DEFAULT block state in EmptyBlockGetter at origin; transparent NONE excluded. Euclidean sRGB, not perceptual distance. Shade=$shade; no textures, biome tint, height/water shading, alternate states or buildability filter.\n${unsupported.size} context-dependent blocks skipped." +
            if (unsupported.isEmpty()) "" else "\n" + unsupported.take(8).joinToString("\n")
    }

    private fun repair(text: String): String {
        val a = UtilityCalculators.tokens(text)
        val estimate: UtilityCalculators.RepairEstimate
        val left: Int
        val right: Int
        val detail: String
        when (a.firstOrNull()) {
            "prior" -> {
                require(a.size == 4) { "prior leftPenalty rightPenalty suppliedWorkLevels" }
                left = UtilityCalculators.integer(a[1], 0); right = UtilityCalculators.integer(a[2], 0)
                estimate = UtilityCalculators.repair(left, right, UtilityCalculators.integer(a[3], 0))
                detail = "Supplied work cost is an assumption, NOT calculated enchantment-combine cost."
            }
            "material" -> {
                require(a.size == 6) { "material damage maxDurability materials leftPenalty rightPenalty" }
                left = UtilityCalculators.integer(a[4], 0); right = UtilityCalculators.integer(a[5], 0)
                estimate = UtilityCalculators.materialRepair(UtilityCalculators.integer(a[1], 0, 1_000_000), UtilityCalculators.integer(a[2], 1, 1_000_000), UtilityCalculators.integer(a[3], 0, 1_000_000), left, right)
                detail = "Assuming valid repair ingredient: ${estimate.consumed} materials used; ${estimate.repaired} durability repaired, floor(maxDurability/4) per material, 1 level/material. No name/enchantment edits."
            }
            else -> error("Use prior or material")
        }
        if (estimate.total == 0) return "No-op: no output; estimated level cost=0. No materials consumed; input prior-work penalties unchanged.\n" +
            "$detail\nNo work performed; prior-work penalties alone do not create an output. Rename-only special case excluded."
        val next = AnvilMenu.calculateIncreasedRepairCost(maxOf(left, right))
        return "Prior-work subtotal=${estimate.prior}; estimated level cost=${estimate.total} (native signed-int saturation).\n" +
            "Next prior-work penalty=$next via native AnvilMenu.calculateIncreasedRepairCost(max(left,right)); input bounds=0..2147483647.\n" +
            "$detail\nSurvival >=40 levels: too expensive; creative differs. Rename-only special case excluded. No universal enchantment-combine calculation: compatibility, rarity, books, discounts, repair eligibility, server rules excluded. Costs are levels, not a fixed XP-point amount."
    }

    private fun brewingTarget(text: String): ItemStack {
        require(text.length <= 256) { "Potion target limit: 256 characters" }
        val a = text.trim().split('@')
        require(a.size in 1..2) { "Use [potion|splash_potion|lingering_potion@]potion_id" }
        val item = when (if (a.size == 1) "potion" else a[0]) {
            "potion" -> Items.POTION
            "splash_potion" -> Items.SPLASH_POTION
            "lingering_potion" -> Items.LINGERING_POTION
            else -> error("Container: potion, splash_potion, lingering_potion")
        }
        val id = requireNotNull(Identifier.tryParse(a.last())) { "Invalid potion ID" }
        val potion = BuiltInRegistries.POTION.get(id).orElseThrow { IllegalArgumentException("Unknown potion: $id") }
        return PotionContents.createItemStack(item, potion)
    }

    private fun potionLabel(stack: ItemStack): String {
        val potion = stack.get(DataComponents.POTION_CONTENTS)?.potion()?.orElse(null)
        val id = potion?.unwrapKey()?.map { it.identifier().toString() }?.orElse("unregistered")
        return "${BuiltInRegistries.ITEM.getKey(stack.item)}${id?.let { "@$it" }.orEmpty()}"
    }

    private fun checkpoint(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException("Stale utility calculation")
    }

    private fun brewingPath(loaded: LocalRecipeIndex.Loaded, target: ItemStack): String =
        brewingPathCancellable(loaded, target) { false }

    private fun brewingPathCancellable(loaded: LocalRecipeIndex.Loaded, target: ItemStack, cancelled: () -> Boolean): String {
        checkpoint(cancelled)
        data class Rule(val id: String, val recipe: BrewingRecipe, val reagent: ItemStack)
        val rules = mutableListOf<Rule>()
        val rejected = mutableListOf<String>()
        for (entry in loaded.entries) {
            checkpoint(cancelled)
            if (!entry.json.isJsonObject || entry.json.asJsonObject.get("type")?.asString != "minecraft:brewing") continue
            try {
                val decoded = LocalRecipeIndex.decode(entry, loaded) as? BrewingRecipe ?: continue
                fun globalItems(input: PotionIngredient): PotionIngredient {
                    val holders = input.ingredient().items().limit(257).toList()
                    require(holders.size <= 256) { "Ingredient alternatives exceed 256" }
                    return PotionIngredient(Ingredient.of(HolderSet.direct(holders.map {
                        checkpoint(cancelled)
                        BuiltInRegistries.ITEM.getOrThrow(it.unwrapKey().orElseThrow())
                    })), input.potions())
                }
                // Resolve local item tags first, then use one item-holder identity for native matching.
                val recipe = BrewingRecipe(globalItems(decoded.input), globalItems(decoded.reagent), decoded.output)
                val reagents = recipe.reagent.ingredient().items().limit(257).toList()
                require(reagents.size <= 256) { "Reagent alternatives exceed 256" }
                val accepted = reagents.map { checkpoint(cancelled); ItemStack(it) }.filter { checkpoint(cancelled); recipe.reagent.test(it) }
                require(accepted.isNotEmpty()) { "No default-stack reagent accepted" }
                require(rules.size + accepted.size <= 8192) { "Brewing rule limit: 8192 reagent alternatives" }
                rules += accepted.map { Rule(entry.id, recipe, it) }
            } catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { rejected += "${entry.id}: ${failure.message}" }
        }
        require(rules.isNotEmpty()) { "No native local brewing rules decoded; ${rejected.take(3).joinToString()}" }
        require(rules.size <= 8192) { "Brewing rule limit: 8192 reagent alternatives" }
        val localPotions = loaded.registries.lookupOrThrow(Registries.POTION)
        val targetPotion = target.get(DataComponents.POTION_CONTENTS)!!.potion().orElseThrow().unwrapKey().orElseThrow()
        // Potion predicates use the local lookup; output templates can hold global potion references.
        fun localPotion(item: net.minecraft.world.item.Item, potion: net.minecraft.core.Holder<net.minecraft.world.item.alchemy.Potion>): ItemStack =
            PotionContents.createItemStack(item, potion)
        val localTarget = localPotion(target.item, localPotions.getOrThrow(targetPotion))
        data class Key(val item: net.minecraft.world.item.Item, val components: Set<net.minecraft.core.component.TypedDataComponent<*>>)
        fun key(stack: ItemStack) = Key(stack.item, stack.immutableComponents().toSet())
        data class Node(val stack: ItemStack, val path: List<String>)
        val start = localPotion(Items.POTION, localPotions.getOrThrow(Potions.WATER.unwrapKey().orElseThrow()))
        val queue = ArrayDeque<Node>(); queue.add(Node(start, emptyList()))
        val visited = hashSetOf(key(start))

        var path: List<String>? = null
        var depthLimited = false

        while (queue.isNotEmpty()) {
            checkpoint(cancelled)
            val node = queue.removeFirst()

            if (key(node.stack) == key(localTarget)) { path = node.path; break }
            if (node.path.size >= 16) { depthLimited = true; continue }
            for (rule in rules) {
                checkpoint(cancelled)
                val input = BrewingInput(node.stack, rule.reagent)
                if (!rule.recipe.matches(input)) continue
                val assembled = rule.recipe.assemble(input)
                // Template outputs use copied item holders; direct Ingredient matching needs global ones.
                val output = if (assembled.isEmpty) assembled else ItemStack(BuiltInRegistries.ITEM.getOrThrow(BuiltInRegistries.ITEM.getResourceKey(assembled.item).orElseThrow()), assembled.count, assembled.componentsPatch)
                output.get(DataComponents.POTION_CONTENTS)?.let { contents ->
                    contents.potion().orElse(null)?.unwrapKey()?.orElse(null)?.let { potionKey ->
                        output.set(DataComponents.POTION_CONTENTS, contents.withPotion(localPotions.getOrThrow(potionKey)))
                    }
                }
                if (output.isEmpty || !visited.add(key(output))) continue
                require(visited.size <= 4096) { "Brewing search exceeds 4096 states; target unsupported by bounded search" }
                queue.add(Node(output, node.path + "+ ${potionLabel(rule.reagent)} => ${potionLabel(output)} [${rule.id}]"))
            }
        }
        return "Start: ${potionLabel(start)}\nTarget: ${potionLabel(target)}\n" +
            (path?.let { if (it.isEmpty()) "Already water; no brewing needed." else it.joinToString("\n") + "\n${it.size} shortest ingredient steps; vanilla nominal ${it.size * 20}s; 1 reagent/step for up to 3 bottles; 1 blaze powder powers 20 operations." }
                ?: "No path in local recipes${if (depthLimited) " within 16 steps" else ""}. Visited ${visited.size} states.") +
            "\nNative BrewingRecipe.matches/assemble from shared LocalRecipeIndex: shipped vanilla/mod packs, local tags/default registries; NOT server/world datapacks or a synchronized server recipe list. Bound: 16 steps, 4096 states, 8192 reagent alternatives; default reagent stacks only.\n${rejected.size} brewing recipes skipped; ${loaded.unsupported.size} shared local-data issues." +
            if (rejected.isEmpty()) "" else "\n" + rejected.take(8).joinToString("\n")
    }
}
