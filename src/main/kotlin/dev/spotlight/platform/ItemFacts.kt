package dev.spotlight.platform

import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect
import net.minecraft.world.item.consume_effects.ClearAllStatusEffectsConsumeEffect
import net.minecraft.world.item.consume_effects.PlaySoundConsumeEffect
import net.minecraft.world.item.consume_effects.RemoveStatusEffectsConsumeEffect
import net.minecraft.world.item.consume_effects.TeleportRandomlyConsumeEffect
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
        stack.get(DataComponents.EQUIPPABLE)?.let { return "Equipment: ${it.slot().serializedName}" }
        stack.get(DataComponents.ENCHANTABLE)?.let { return "Enchantability ${it.value()}" }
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
            stack.get(DataComponents.ENCHANTABLE)?.let { fact("Enchantability: ${it.value()}") }
            stack.get(DataComponents.FOOD)?.let {
                fact("Nutrition: ${it.nutrition()} hunger points")
                fact("Saturation: ${number(it.saturation().toDouble())} points (before hunger cap)")
            }
            stack.get(DataComponents.CONSUMABLE)?.let {
                fact("Consume duration: ${number(it.consumeSeconds().toDouble())} seconds")
                it.onConsumeEffects().forEach { effect ->
                    when (effect) {
                        is ApplyStatusEffectsConsumeEffect -> {
                            val chance = if (effect.probability() >= 1f) "" else " (${number(effect.probability().toDouble() * 100)}% chance)"
                            effect.effects().forEach { instance ->
                                val name = instance.effect.value().displayName.string
                                val level = if (instance.amplifier > 0) " " + Component.translatable("potion.potency.${instance.amplifier}").string else ""
                                val duration = if (instance.duration == MobEffectInstance.INFINITE_DURATION) "infinite" else "${number(instance.duration / 20.0)}s"
                                fact("Effect: $name$level $duration$chance")
                            }
                        }
                        is RemoveStatusEffectsConsumeEffect -> {
                            val names = effect.effects().joinToString(", ") { holder -> holder.value().displayName.string }
                            fact("Removes: ${names.ifEmpty { "${effect.effects().size()} effect categories" }}")
                        }
                        is ClearAllStatusEffectsConsumeEffect -> fact("Clears all status effects")
                        is TeleportRandomlyConsumeEffect -> fact("Random teleport within ${number(effect.diameter().toDouble())} blocks")
                        is PlaySoundConsumeEffect -> fact("Plays sound on consume")
                        else -> fact("Other consume effect")
                    }
                }
            }
            stack.get(DataComponents.EQUIPPABLE)?.let { fact("Equipment slot: ${it.slot().serializedName}") }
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

    private fun consumeEffects(stack: ItemStack): List<String> =
        stack.get(DataComponents.CONSUMABLE)?.onConsumeEffects()?.flatMap { effect ->
            when (effect) {
                is ApplyStatusEffectsConsumeEffect -> effect.effects().map { instance ->
                    val level = if (instance.amplifier > 0) " " + Component.translatable("potion.potency.${instance.amplifier}").string else ""
                    val chance = if (effect.probability() >= 1f) "" else " (${number(effect.probability().toDouble() * 100)}%)"
                    instance.effect.value().displayName.string + level + chance
                }
                is RemoveStatusEffectsConsumeEffect -> listOf("removes " + effect.effects().joinToString(", ") { it.value().displayName.string })
                is ClearAllStatusEffectsConsumeEffect -> listOf("clears all effects")
                is TeleportRandomlyConsumeEffect -> listOf("random teleport")
                else -> emptyList()
            }
        }.orEmpty()

    private fun number(value: Double) = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
}
