package zone.hory.spotlight.core

import zone.hory.spotlight.commands.Smelter
import zone.hory.spotlight.commands.smeltTicks
import zone.hory.spotlight.commands.fuelCount

fun main() {
    check(smeltTicks(1, Smelter.FURNACE) == 200L)
    check(smeltTicks(64, Smelter.SMOKER) == 6400L)
    check(smeltTicks(12, Smelter.BLAST_FURNACE) == 1200L)
    check(smeltTicks(-1, Smelter.FURNACE) == 0L)
    check(fuelCount(1, 1600) == 1)
    check(fuelCount(9, 1600) == 2)
    check(fuelCount(0, 1600) == 0)
    check(fuelCount(1, null) == null)
    check(fuelCount(1, 0) == null)
}
