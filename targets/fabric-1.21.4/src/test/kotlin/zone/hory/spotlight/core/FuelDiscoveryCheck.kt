package zone.hory.spotlight.core

import zone.hory.spotlight.commands.discoveredFuelItems
import net.minecraft.world.item.Items

fun main() {
    net.minecraft.SharedConstants.tryDetectVersion()
    net.minecraft.server.Bootstrap.bootStrap()
    check(discoveredFuelItems(listOf(Items.COAL to true, Items.STONE to false), listOf(Items.BLAZE_ROD, Items.AIR)).toSet() == setOf(Items.COAL, Items.BLAZE_ROD))
    check(discoveredFuelItems(emptyList(), listOf(Items.AIR)).isEmpty())
    val values = net.minecraft.world.level.block.entity.FuelValues.vanillaBurnTimes(
        net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY), net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS)
    check(values.burnDuration(net.minecraft.world.item.ItemStack(Items.COAL)) == 1600)
    check(values.burnDuration(net.minecraft.world.item.ItemStack(Items.STONE)) == 0)


}
