package dev.spotlight.platform

import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import java.util.Locale

object ItemFacts {
    fun summary(stack: ItemStack): String? {
        if (stack.isEmpty) return null
        stack.get(DataComponents.FOOD)?.let {
            val base = "Hunger ${it.nutrition()} · Saturation ${number(it.saturation().toDouble())}"
            val effects = consumeEffects(stack)
            return if (effects.isEmpty()) base else base + " · " + effects.joinToString(", ")
        }
        song(stack)?.let {
            val seconds = it.lengthInSeconds().toInt().coerceAtLeast(0)
            return "Comparator ${it.comparatorOutput()} · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        }
        if (stack.maxDamage > 0) return "Durability ${(stack.maxDamage - stack.damageValue).coerceAtLeast(0)} / ${stack.maxDamage}"
        net.minecraft.world.item.Equipable.get(stack)?.let { return "Equipment: ${it.equipmentSlot.serializedName}" }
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
            if (stack.maxDamage > 0) fact("Durability: ${(stack.maxDamage - stack.damageValue).coerceAtLeast(0)} / ${stack.maxDamage}" +
                if (stack.has(DataComponents.UNBREAKABLE)) " (unbreakable)" else "")
            if (stack.item.enchantmentValue > 0) fact("Enchantability: ${stack.item.enchantmentValue}")
            stack.get(DataComponents.FOOD)?.let { food ->
                fact("Nutrition: ${food.nutrition()} hunger points")
                fact("Saturation: ${number(food.saturation().toDouble())} points (before hunger cap)")
                fact("Consume duration: ${number(food.eatSeconds().toDouble())} seconds")
                food.effects().forEach { possible ->
                    val instance = possible.effect()
                    val chance = if (possible.probability() >= 1f) "" else " (${number(possible.probability().toDouble() * 100)}% chance)"
                    val name = instance.effect.value().displayName.string
                    val level = if (instance.amplifier > 0) " " + Component.translatable("potion.potency.${instance.amplifier}").string else ""
                    val duration = if (instance.duration == MobEffectInstance.INFINITE_DURATION) "infinite" else "${number(instance.duration / 20.0)}s"
                    fact("Effect: $name$level $duration$chance")
                }
            }
            // 1.21.1 has no CONSUMABLE component; milk/honey/chorus consume behaviors are hardcoded in vanilla items.
            when (stack.item) {
                Items.MILK_BUCKET -> fact("Clears all status effects")
                Items.HONEY_BOTTLE -> fact("Removes: " + MobEffects.POISON.value().displayName.string)
                Items.CHORUS_FRUIT -> fact("Random teleport within 16 blocks")
            }
            net.minecraft.world.item.Equipable.get(stack)?.let { fact("Equipment slot: ${it.equipmentSlot.serializedName}") }
            song(stack)?.let { song ->
                run {
                    add(Component.literal("Track: ").append(song.description()))
                    fact("Track duration: ${number(song.lengthInSeconds().toDouble())} seconds")
                    fact("Comparator output: ${song.comparatorOutput()}")
                }
            }
            stack.get(DataComponents.ATTRIBUTE_MODIFIERS)?.modifiers()?.forEach { entry ->
                val modifier = entry.modifier()
                add(Component.literal("Attribute bonus [${entry.slot().serializedName}]: ")
                    .append(Component.translatable(entry.attribute().value().descriptionId))
                    .append(" ${number(modifier.amount())} (${modifier.operation().serializedName})"))
            }
        }
    }

    private fun song(stack: ItemStack): net.minecraft.world.item.JukeboxSong? {
        val song = stack.get(DataComponents.JUKEBOX_PLAYABLE)?.song() ?: return null
        val lookup = net.minecraft.client.Minecraft.getInstance()?.level?.registryAccess()
        return if (lookup != null) song.unwrap(lookup).orElse(null)?.value() else song.unwrap(net.minecraft.data.registries.VanillaRegistries.createLookup()).orElse(null)?.value()
    }

    private fun consumeEffects(stack: ItemStack): List<String> {
        val food = stack.get(DataComponents.FOOD)?.effects()?.map { possible ->
            val instance = possible.effect()
            val level = if (instance.amplifier > 0) " " + Component.translatable("potion.potency.${instance.amplifier}").string else ""
            val chance = if (possible.probability() >= 1f) "" else " (${number(possible.probability().toDouble() * 100)}%)"
            instance.effect.value().displayName.string + level + chance
        }.orEmpty()
        val special = when (stack.item) {
            Items.MILK_BUCKET -> listOf("clears all effects")
            Items.HONEY_BOTTLE -> listOf("removes " + MobEffects.POISON.value().displayName.string)
            Items.CHORUS_FRUIT -> listOf("random teleport")
            else -> emptyList()
        }
        return food + special
    }

    private fun number(value: Double) = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
}
