package zone.hory.spotlight.platform

import zone.hory.spotlight.core.MiningEstimate
import net.minecraft.client.Minecraft
import net.minecraft.tags.BlockTags
import net.minecraft.tags.FluidTags
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.FireBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.core.Holder
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.Block
import net.minecraft.network.chat.Component
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.item.ChorusFruitItem
import net.minecraft.world.item.HoneyBottleItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.MilkBucketItem
import net.minecraft.world.item.RecordItem
import net.minecraft.world.item.UseAnim
import java.util.Locale

object ItemFacts {
    data class BlockInfo(
        val block: Block, val hardness: Float, val blastResistance: Float, val light: Int, val piston: String,
        val burnOdds: Int? = null, val igniteOdds: Int? = null,
    )

    // Only accessors are cached; never cache player, inventory, tags or fire values.
    private val fireAccessors by lazy {
        listOf("getBurnOdds", "getIgniteOdds").map { name ->
            runCatching { FireBlock::class.java.getDeclaredMethod(name, BlockState::class.java).also { it.trySetAccessible() } }.getOrNull()
        }
    }

    private fun fireOdds(state: BlockState): List<Int?> = fireAccessors.map { method ->
        runCatching { method?.invoke(Blocks.FIRE, state) as? Int }.getOrNull()
    }

    private val miningTags = listOf(
        BlockTags.MINEABLE_WITH_PICKAXE to "pickaxe", BlockTags.MINEABLE_WITH_AXE to "axe",
        BlockTags.MINEABLE_WITH_SHOVEL to "shovel", BlockTags.MINEABLE_WITH_HOE to "hoe",
    )

    private fun minimumTier(state: BlockState): String? = when {
        !state.requiresCorrectToolForDrops() -> null
        state.`is`(BlockTags.NEEDS_DIAMOND_TOOL) -> "diamond"
        state.`is`(BlockTags.NEEDS_IRON_TOOL) -> "iron"
        state.`is`(BlockTags.NEEDS_STONE_TOOL) -> "stone"
        else -> null
    }

    /** Default-state facts; invoke each refresh so held item and player modifiers stay live. */
    fun contextFacts(blockId: String): List<Component> {
        val info = block(blockId) ?: return emptyList()
        val state = info.block.defaultBlockState()
        return buildList {
            fun fact(text: String) { add(Component.literal(text)) }
            fact("Harvest: " + if (state.requiresCorrectToolForDrops()) "correct tool required" else "no tool required")
            val tags = info.block.builtInRegistryHolder().tags().map { it.location().toString() }
                .filter { it.contains(":mineable/") || it.substringAfter(':').startsWith("needs_") || it.substringAfter(':').startsWith("incorrect_for_") }.toList()
            tags.forEach { fact("Tool tag: #$it") }
            fact("Fire (default): burn ${info.burnOdds ?: "unknown"} · ignite ${info.igniteOdds ?: "unknown"}")
            fact("Fire odds are scores, not %")
            val player = Minecraft.getInstance()?.player
            if (player == null) {
                fact("Mining: join a world for held-tool estimate")
                return@buildList
            }
            val held = player.mainHandItem
            add(Component.literal("Held: ").append(if (held.isEmpty) Component.literal("empty hand") else held.hoverName))
            val qualifies = player.hasCorrectToolForDrops(state)
            fact("Held harvest: ${if (qualifies) "qualifies" else "does not qualify"} (tool check only)")
            val ticks = MiningEstimate.ticks(info.hardness, player.getDestroySpeed(state), qualifies)
            fact("Mining (default, survival): " + when {
                info.hardness < 0f -> "unbreakable"
                ticks == null -> "no finite estimate"
                else -> "${number(ticks / 20.0)}s · $ticks ticks"
            })
            fact("Current held/enchantments/effects/attributes")
            fact("On ground: ${player.onGround()} · underwater: ${player.isEyeInFluid(FluidTags.WATER)}")
            fact("20 TPS · no repeat delay; not target state")
        }
    }

    fun block(id: String): BlockInfo? {
        val key = ResourceLocation.tryParse(id) ?: return null
        val block = BuiltInRegistries.BLOCK.getOptional(key).orElse(null) ?: return null
        val state = block.defaultBlockState()
        val odds = fireOdds(state)
        return BlockInfo(block, state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
            block.explosionResistance, state.lightEmission, state.pistonPushReaction.name, odds[0], odds[1])
    }
    fun searchMetadata(stack: ItemStack): List<String> = stackMetadata(stack, includeStored = true)

    internal fun stackMetadata(stack: ItemStack, includeStored: Boolean): List<String> = buildList {
        add("stack:${stack.maxStackSize}")
        if (stack.maxDamage > 0) add("durability:${stack.maxDamage}")
        if (stack.isEdible) add("is:food")
        if (stack.isEnchanted ||
            (includeStored && !net.minecraft.world.item.EnchantedBookItem.getEnchantments(stack).isEmpty())) add("is:enchanted")
    }

    internal fun operatorMetadata(base: List<String>, holder: Holder<*>, color: String?): List<String> = buildList {
        // Replace the legacy fuzzy-only logs alias with the actual qualified holder tags.
        addAll(base.filterNot { it == "tag:logs" })
        holder.tags().forEach { add("tag:${it.location()}") }
        if (color != null) add("color:$color")
    }

    fun searchMetadata(id: String, block: Block): List<String> {
        val state = block.defaultBlockState()
        val tools = miningTags.filter { state.`is`(it.first) }.map { "tool:${it.second}" }
        val tier = minimumTier(state)
        return listOfNotNull(
            "light:${state.lightEmission}",
            *tools.toTypedArray(),
            tier?.let { "tier:$it" },
            "stack:${ItemStack(block.asItem()).maxStackSize}",

            if (state.`is`(net.minecraft.tags.BlockTags.LOGS)) "tag:logs" else null,
        )
    }

    fun summary(stack: ItemStack): String? {
        if (stack.isEmpty) return null
        stack.item.foodProperties?.let {
            val base = "Hunger ${it.nutrition} · Saturation ${number((it.nutrition * it.saturationModifier * 2).toDouble())}"
            val effects = consumeEffects(stack)
            return if (effects.isEmpty()) base else base + " · " + effects.joinToString(", ")
        }
        (stack.item as? RecordItem)?.let {
            val seconds = it.lengthInTicks / 20
            return "Comparator ${it.analogOutput} · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        }
        if (stack.maxDamage > 0) return "Durability ${(stack.maxDamage - stack.damageValue).coerceAtLeast(0)} / ${stack.maxDamage}"
        net.minecraft.world.item.Equipable.get(stack)?.let { return "Equipment: ${it.equipmentSlot.name.lowercase(Locale.ROOT)}" }
        if (stack.item.enchantmentValue > 0) return "Enchantability ${stack.item.enchantmentValue}"
        val consume = consumeEffects(stack)
        if (consume.isNotEmpty()) return consume.joinToString(", ")
        return "Stack ${stack.maxStackSize}"
    }
    fun describe(stack: ItemStack): List<Component> {
        if (stack.isEmpty) return emptyList()
        return buildList {
            fun fact(text: String) { add(Component.literal(text)) }
            fact("Max stack: ${stack.maxStackSize}")
            if (stack.maxDamage > 0) fact("Durability: ${stack.maxDamage - stack.damageValue} / ${stack.maxDamage}")
            fact("Enchantability: ${stack.item.enchantmentValue}")
            stack.item.foodProperties?.let {
                fact("Nutrition: ${it.nutrition} hunger points")
                fact("Saturation: ${number((it.nutrition * it.saturationModifier * 2).toDouble())} points (before hunger cap)")
            }
            if (stack.useAnimation != UseAnim.NONE) {
                fact("Consume duration: ${number(stack.getUseDuration() / 20.0)} seconds")
                stack.item.foodProperties?.effects?.forEach { pair ->
                    val instance = pair.first
                    val probability = pair.second
                    val chance = if (probability >= 1f) "" else " (${number(probability.toDouble() * 100)}% chance)"
                    val name = instance.effect.displayName.string
                    val level = if (instance.amplifier > 0) " " + Component.translatable("potion.potency.${instance.amplifier}").string else ""
                    val duration = if (instance.duration == MobEffectInstance.INFINITE_DURATION) "infinite" else "${number(instance.duration / 20.0)}s"
                    fact("Effect: $name$level $duration$chance")
                }
                when (stack.item) {
                    is HoneyBottleItem -> fact("Removes: ${MobEffects.POISON.displayName.string}")
                    is MilkBucketItem -> fact("Clears all status effects")
                    is ChorusFruitItem -> fact("Random teleport within 16 blocks")
                }
            }
            net.minecraft.world.item.Equipable.get(stack)?.let { fact("Equipment slot: ${it.equipmentSlot.name.lowercase(Locale.ROOT)}") }
            (stack.item as? RecordItem)?.let {
                add(Component.translatable(it.descriptionId + ".desc"))
                fact("Track duration: ${number(it.lengthInTicks / 20.0)} seconds")
                fact("Comparator output: ${it.analogOutput}")
            }
            net.minecraft.world.entity.EquipmentSlot.values().forEach { slot ->
                stack.getAttributeModifiers(slot).entries().forEach { entry ->
                    add(Component.literal("Attribute bonus [${slot.name.lowercase(Locale.ROOT)}]: ")
                        .append(Component.translatable(entry.key.descriptionId)).append(" ${number(entry.value.amount)} (${entry.value.operation.name.lowercase(Locale.ROOT)})"))
                }
            }
        }
    }
    private fun consumeEffects(stack: ItemStack): List<String> {
        val food = stack.item.foodProperties?.effects?.map { pair ->
            val instance = pair.first
            val probability = pair.second
            val level = if (instance.amplifier > 0) " " + Component.translatable("potion.potency.${instance.amplifier}").string else ""
            val chance = if (probability >= 1f) "" else " (${number(probability.toDouble() * 100)}%)"
            instance.effect.displayName.string + level + chance
        }.orEmpty()
        val special = when (stack.item) {
            is MilkBucketItem -> listOf("clears all effects")
            is HoneyBottleItem -> listOf("removes " + MobEffects.POISON.displayName.string)
            is ChorusFruitItem -> listOf("random teleport")
            else -> emptyList()
        }
        return food + special
    }

    private fun number(value: Double) = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
}
