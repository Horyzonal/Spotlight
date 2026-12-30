package zone.hory.spotlight.platform

import zone.hory.spotlight.core.regionCloneCountQualifier

internal object RegionSelectionCheck {
    @JvmStatic fun main(args: Array<String>) {
        fun fails(block: () -> Unit) = check(runCatching(block).isFailure)
        val fill = RegionSelectionState("minecraft:stone", "outline")
        fails { fill.command(-64, 319) }
        fails { fill.select(false, RegionPoint(0, 0, 0)) }
        fill.select(true, RegionPoint(4, 5, 6))
        fill.select(false, RegionPoint(1, 2, 3))
        check(fill.volume() == 64L)
        check(fill.command(-64, 319) == "/fill 1 2 3 4 5 6 minecraft:stone outline")
        fill.select(true, RegionPoint(1, -65, 3))
        fails { fill.command(-64, 319) }
        fails { RegionSelectionState("minecraft:stone\nkill", "replace") }
        fails { RegionSelectionState("minecraft:stone", "replace dirt") }
        fails { RegionSelectionState(null, "normal", "filtered") }
        fails { RegionSelectionState(null, "normal\nkill") }
        for (filter in listOf(null, "minecraft:stone", "minecraft:air")) {
            val replace = RegionSelectionState("minecraft:glass", "replace", replaceBlockId = filter)
            replace.select(true, RegionPoint(4, 5, 6))
            replace.select(false, RegionPoint(1, 2, 3))
            check(replace.command(-64, 319) == "/fill 1 2 3 4 5 6 minecraft:glass replace" +
                (filter?.let { " $it" } ?: ""))
        }
        for (mode in listOf("destroy", "keep", "hollow", "outline")) {
            fails { RegionSelectionState("minecraft:stone", mode, replaceBlockId = "minecraft:air") }
        }
        for (filter in listOf("stone", "minecraft:stone\nkill", "minecraft:stone destroy",
            "#minecraft:logs", "minecraft:stone[axis=y]", "")) {
            fails { RegionSelectionState("minecraft:stone", "replace", replaceBlockId = filter) }
        }
        fails { RegionSelectionState(null, "normal", "replace", "minecraft:stone") }
        check(regionCloneCountQualifier("masked").contains("upper bound"))
        check(regionCloneCountQualifier("masked").contains("non-air"))
        check(regionCloneCountQualifier("replace").isEmpty())
        val clone = RegionSelectionState(null, "normal", "masked")
        clone.select(true, RegionPoint(4, 5, 6))
        clone.select(false, RegionPoint(1, 2, 3))
        fails { clone.command(-64, 319) }
        clone.select(true, RegionPoint(10, 20, 30))
        check(clone.destinationBounds() == RegionPoint(10, 20, 30) to RegionPoint(13, 23, 33))
        check(clone.command(-64, 319) == "/clone 1 2 3 4 5 6 10 20 30 masked normal")
        clone.select(true, RegionPoint(10, 318, 30))
        fails { clone.command(-64, 319) }
        clone.select(true, RegionPoint(29_999_998, 20, 30))
        fails { clone.command(-64, 319) }
        clone.select(true, RegionPoint(Int.MAX_VALUE, 20, 30))
        fails { clone.command(-64, 319) }
        clone.select(false, RegionPoint(2, 3, 4))
        check(clone.destination == null)
        fails { clone.command(-64, 319) }
        val bounds = RegionSelectionState("minecraft:stone", "replace")
        bounds.select(true, RegionPoint(0, -64, 0))
        bounds.select(false, RegionPoint(0, 319, 0))
        check(bounds.command(-64, 319) == "/fill 0 -64 0 0 319 0 minecraft:stone replace")
        bounds.select(false, RegionPoint(0, 320, 0))
        fails { bounds.command(-64, 319) }
        val large = RegionSelectionState("minecraft:air", "replace")
        large.select(true, RegionPoint(-29_999_999, -64, -29_999_999))
        large.select(false, RegionPoint(29_999_999, 319, 29_999_999))
        check(large.volume() == 59_999_999L * 384 * 59_999_999)
        fails { large.command(-64, 319) }
        val capped = RegionSelectionState("minecraft:air", "replace")
        capped.select(true, RegionPoint(0, 0, 0))
        capped.select(false, RegionPoint(31, 31, 31))
        check(capped.volume() == 32768L)
        check(capped.command(-64, 319).startsWith("/fill "))
        capped.select(false, RegionPoint(32, 31, 31))
        fails { capped.command(-64, 319) }
        println("RegionSelectionCheck passed")
    }
}
