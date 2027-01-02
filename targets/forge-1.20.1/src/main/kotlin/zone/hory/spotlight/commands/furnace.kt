package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.reportDebug
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.FurnaceCalculatorScreen
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items


import zone.hory.spotlight.platform.CraftingRecipes


internal fun registerSmeltTime() {
    registerCommand("smelt_time", "Smelting time", "Estimate smelting time for an amount and furnace type.", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.setScreen(FurnaceCalculatorScreen(client.screen))
    }
}

internal fun smeltTicks(quantity: Int, furnace: Smelter): Long = quantity.coerceAtLeast(0).toLong() * furnace.ticks

internal enum class Smelter(val label: String, val ticks: Int) {
    FURNACE("Furnace", 200), SMOKER("Smoker", 100), BLAST_FURNACE("Blast furnace", 100)
}

internal data class FuelChoice(val item: Item, val burnTicks: Int?, val unresolvedReason: String? = null)

internal fun fuelCount(items: Int, burnTicks: Int?, ticksPerItem: Int = 200): Int? =
    if (items < 0 || burnTicks == null || burnTicks <= 0 || ticksPerItem <= 0) null
    else ((items.toLong() * ticksPerItem + burnTicks - 1) / burnTicks).toInt()


internal fun discoveredFuelItems(registryItems: Iterable<Pair<Item, Boolean>>, recipeItems: Iterable<Item>): List<Item> =
    (registryItems.filter { it.second }.map { it.first } + recipeItems.filterNot { it == Items.AIR }).distinct()

internal fun fuelItems(): List<FuelChoice> {
    val fuels = net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity.getFuel()
    fun burnTime(item: Item): Int = ItemStack(item).getBurnTime(null).let { if (it < 0) fuels[item] ?: 0 else it }
    val candidates = discoveredFuelItems(BuiltInRegistries.ITEM.map { it to (burnTime(it) > 0) }, CraftingRecipes.fuelChoices().map { it.item })
    return candidates.map { item ->
        val ticks = burnTime(item).takeIf { it > 0 }
        FuelChoice(item, ticks, if (ticks == null) "No positive furnace burn time" else null)
    }.sortedBy { ItemStack(it.item).hoverName.string }
}

internal fun reportFuelEstimate(items: Int, fuel: Item, burnTicks: Int) {
    val needed = fuelCount(items, burnTicks) ?: return
    reportDebug("Fuel estimate", "$items items: $needed × ${ItemStack(fuel).hoverName.string} ($burnTicks ticks per fuel)")
}
