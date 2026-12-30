package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import java.nio.ByteBuffer

object BlockPaletteCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        check(BlockPalette.isFullBlock("minecraft:stone"))
        check(BlockPalette.isFullBlock("minecraft:glass"))
        check(!BlockPalette.isFullBlock("minecraft:oak_slab"))
        check(!BlockPalette.isFullBlock("minecraft:oak_stairs"))
        check(!BlockPalette.isFullBlock("minecraft:oak_fence"))
        check(!BlockPalette.isFullBlock("minecraft:air"))
        check(!BlockPalette.isFullBlock("missing:block"))

        check(BlockPalette.colorName(0xFFFFFF) == "white")
        check(BlockPalette.colorName(0x000000) == "black")
        check(BlockPalette.colorName(0x3AB3DA) == "light_blue")
        check(BlockPalette.colorName(0xB12E26) == "red")
        check(BlockPalette.validId("minecraft:oak_planks") != null)
        listOf("../oak", "minecraft:a/../b", "A:B", "x".repeat(257), "/absolute").forEach { check(BlockPalette.validId(it) == null) }
        check(BlockPalette.fallbackFamily("other:oak_log").isEmpty())
        check("minecraft:dark_oak_planks" in BlockPalette.fallbackFamily("minecraft:dark_oak_log"))
        check("minecraft:oak_planks" !in BlockPalette.fallbackFamily("minecraft:dark_oak_log"))
        val family = BlockPalette.family("minecraft:oak_planks")
        check(family.second == "Native BlockFamilies")
        check("minecraft:oak_stairs" in family.first)
        check("minecraft:birch_planks" !in family.first)
        check(BlockPalette.family("other:unknown").first.isEmpty())
        val files = mapOf(
            "test:models/block/child.json" to """{"parent":"test:block/base","textures":{"surface":"test:block/red"}}""",
            "test:models/block/base.json" to """{"textures":{"all":"#surface"},"elements":[{"faces":{"north":{"texture":"#all"}}}]}""",
            "test:blockstates/thing.json" to """{"variants":{"":{"model":"test:block/child"}}}""",
            "test:models/block/cycle.json" to """{"parent":"test:block/cycle"}""",
            "test:models/block/alias.json" to """{"textures":{"particle":"#a","a":"#particle"}}"""
        )
        fun resolver() = PaletteTextureResolver { id, _ -> files[id.toString()]?.toByteArray() }
        check(resolver().texture("test:thing") == "test:block/red")
        check(resolver().resolve("test:block/cycle") == null)
        check(resolver().resolve("test:block/alias") == null)
        check(resolver().resolve("test:missing") == null)
        val header = ByteArray(33)
        byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10).copyInto(header)
        ByteBuffer.wrap(header).apply { putInt(8, 13); putInt(12, 0x49484452); putInt(16, 16); putInt(20, 16) }
        check(BlockPalette.validPng(header))
        ByteBuffer.wrap(header).putInt(16, 65536)
        check(!BlockPalette.validPng(header))
        check(!BlockPalette.validPng(ByteArray(0)))
                val red = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==")
                check(BlockPalette.averagePng(red) == 0xFF0000)
                check(BlockPalette.averagePng(header) == null)
        println("BlockPaletteCheck passed")
    }
}
