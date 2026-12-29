package zone.hory.spotlight.core

import zone.hory.spotlight.commands.discoveredFuelItems
import net.minecraft.world.item.Items

fun main() {
    net.minecraft.SharedConstants.tryDetectVersion()
    net.minecraft.server.Bootstrap.bootStrap()
    check(discoveredFuelItems(listOf(Items.COAL to true, Items.STONE to false), listOf(Items.BLAZE_ROD, Items.AIR)).toSet() == setOf(Items.COAL, Items.BLAZE_ROD))
    check(discoveredFuelItems(emptyList(), listOf(Items.AIR)).isEmpty())


    val fuels = zone.hory.spotlight.commands.fuelItems().associateBy { it.item }
    check(fuels[Items.COAL]?.burnTicks == 1600)
    check(Items.STONE !in fuels)
}
