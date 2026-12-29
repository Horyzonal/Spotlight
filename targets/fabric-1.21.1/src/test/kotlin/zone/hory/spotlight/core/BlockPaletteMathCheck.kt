package zone.hory.spotlight.core

object BlockPaletteMathCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(BlockPaletteMath.parseHex("#aBcD09") == 0xABCD09)
        listOf("#fff", " 000000", "1234567", "-00000", "GGGGGG").forEach { check(BlockPaletteMath.parseHex(it) == null) }
        check(BlockPaletteMath.hex(0x12AB) == "#0012AB")
        check(BlockPaletteMath.average(2, 1) { x, _ -> if (x == 0) 0xFFFF0000.toInt() else 0x000000FF } == 0xFF0000)
        check(BlockPaletteMath.average(1, 1) { _, _ -> 0 } == null)
        check(BlockPaletteMath.average(2, 1) { x, _ -> if (x == 0) -1 else 0xFF000000.toInt() } == 0x808080)
        check(runCatching { BlockPaletteMath.average(Int.MAX_VALUE, 2) { _, _ -> 0 } }.isFailure)
        val palette = listOf(BlockPaletteColor("black", 0), BlockPaletteColor("white", 0xFFFFFF))
        check(BlockPaletteMath.similar(palette, 0).first().id == "black")
        check(BlockPaletteMath.distance(0x123456, 0x123456) == 0.0)
        check(BlockPaletteMath.targets(0x123456, 0xABCDEF, 16).let { it.size == 16 && it.first() == 0x123456 && it.last() == 0xABCDEF })
        check(BlockPaletteMath.gradient(palette, 0, 0, 8).map { it.id } == List(8) { "black" })
        check(BlockPaletteMath.gradient(emptyList(), 0, 0, 2).isEmpty())
        listOf(1, 17).forEach { check(runCatching { BlockPaletteMath.targets(0, 0, it) }.isFailure) }
        println("BlockPaletteMathCheck passed")
    }
}
