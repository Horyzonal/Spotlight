package zone.hory.spotlight.core

import zone.hory.spotlight.FuelTicks
import zone.hory.spotlight.commands.discoveredFuelItems
import net.minecraft.world.item.Items
import net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt

fun main() {
    net.minecraft.SharedConstants.tryDetectVersion()
    net.minecraft.server.Bootstrap.bootStrap()
    check(discoveredFuelItems(listOf(Items.COAL to true, Items.STONE to false), listOf(Items.BLAZE_ROD, Items.AIR)).toSet() == setOf(Items.COAL, Items.BLAZE_ROD))
    check(discoveredFuelItems(emptyList(), listOf(Items.AIR)).isEmpty())


    val constant = FuelTicks.resolve(ResolvableInt.Constant(1600))
    check(constant.ticks() == 1600 && constant.reason() == null)
    check(FuelTicks.resolve(ResolvableInt.Constant(0)).reason().contains("positive"))
    val dynamic = FuelTicks.resolve(ResolvableInt.fromKey(net.minecraft.world.level.storage.loot.providers.number.ints.ContextIntProviders.COOKING_TIME_COAL))
    check(dynamic.ticks() == null && dynamic.reason().contains("requires loot-context evaluation"))
    check(FuelTicks.resolve(ResolvableInt.Constant(1600)).ticks() == 1600)
}
