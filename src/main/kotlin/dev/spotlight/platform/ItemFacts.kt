package dev.spotlight.platform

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
