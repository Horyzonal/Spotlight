package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries

import net.minecraft.server.Bootstrap
import net.minecraft.world.food.FoodProperties
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

object ItemFactsCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val mock = """["apple",["Apple","Bad"],["",""],["https://minecraft.wiki/wiki/Apple","https://evil.example/wiki/Bad"]]"""
        check(WikiSearch.parse(mock.toByteArray()).map { it.title } == listOf("Apple"))
        listOf("http://minecraft.wiki/wiki/A", "https://minecraft.wiki.evil/wiki/A", "https://minecraft.wiki@evil.example/wiki/A",
            "javascript:alert(1)", "https://minecraft.wiki/wiki/../api.php", "https://minecraft.wiki/wiki/%2e%2e/api.php",
            "https://minecraft.wiki/wiki/A?redirect=evil", "https://minecraft.wiki:444/wiki/A").forEach {
            check(WikiSearch.articleUrl(it) == null) { it }
        }
        check(WikiSearch.articleUrl("https://minecraft.wiki/wiki/Apple#Food") != null)
        check(WikiSearch.articleUrl("https://minecraft.wiki/w/Diamond") != null)
        check(WikiSearch.articleUrl("https://minecraft.wiki/w/%2e%2e/api.php") == null)
        val liveShape = """["diamond",["Diamond","Diamond Ore"],["",""],["https://minecraft.wiki/w/Diamond","https://minecraft.wiki/w/Diamond_Ore"]]"""
        check(WikiSearch.parse(liveShape.toByteArray()).map { it.title } == listOf("Diamond", "Diamond Ore"))
        check(runCatching { WikiSearch.parse(ByteArray(65537)) }.isFailure)
        check(runCatching { WikiSearch.parse("[]".toByteArray()) }.isFailure)
        check(runCatching { WikiSearch.parse("[\"x\",[\"A\"],[],[]]".toByteArray()) }.isFailure)
        check(WikiSearch.parse("[\"missing\",[],[],[]]".toByteArray()).isEmpty())
        val fallback = WikiSearch.browserSearchUrl(" diamond & emerald #雪 ")
        check(fallback.host == "minecraft.wiki" && fallback.path == "/w/Special:Search")
        check(fallback.rawQuery == "search=diamond+%26+emerald+%23%E9%9B%AA" && fallback.fragment == null)
        check(runCatching { WikiSearch.browserSearchUrl(" ") }.isFailure)
        check(runCatching { WikiSearch.browserSearchUrl("x".repeat(201)) }.isFailure)
        check(runCatching { WikiSearch.browserSearchUrl("bad\nquery") }.isFailure)
        check(runCatching { WikiSearch.search(" ") }.isFailure)
        check(runCatching { WikiSearch.search("x".repeat(201)) }.isFailure)
        check(InstalledMods.webLink("file:///tmp/test") == null)
        check(InstalledMods.webLink("https://example.org/issues") != null)

        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(VanillaRegistries.createWorldLookup()).forEach { it.apply() }
        check(ItemFacts.describe(ItemStack.EMPTY).isEmpty())
        val stoneBlock = checkNotNull(ItemFacts.block("minecraft:stone"))
        check(stoneBlock.hardness == 1.5f && stoneBlock.blastResistance == 6f && stoneBlock.light == 0)
        check(stoneBlock.burnOdds == 0 && stoneBlock.igniteOdds == 0)
        val oak = checkNotNull(ItemFacts.block("minecraft:oak_planks"))
        check(oak.burnOdds == 20 && oak.igniteOdds == 5)
        check(checkNotNull(ItemFacts.block("minecraft:oak_leaves")).burnOdds == 60)
        check(checkNotNull(ItemFacts.block("minecraft:crimson_planks")).burnOdds == 0)
        check(ItemFacts.BlockInfo(stoneBlock.block, 1.5f, 6f, 0, "NORMAL").burnOdds == null)
        // Bootstrap has no datapack tags: bind a fixture, then restore the holder.
        val holder = stoneBlock.block.builtInRegistryHolder()
        val previousTags = holder.tags().toList()
        val bindTags = holder.javaClass.getDeclaredMethod("bindTags", Collection::class.java).also { it.isAccessible = true }
        try {
            bindTags.invoke(holder, listOf(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE, net.minecraft.tags.BlockTags.NEEDS_STONE_TOOL))
            val metadata = ItemFacts.searchMetadata("minecraft:stone", stoneBlock.block)
            check("tool:pickaxe" in metadata && "tier:stone" in metadata)
            check("tier:diamond" !in metadata) // Suggested diamond tool is not the minimum tier.
            bindTags.invoke(holder, listOf(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE, net.minecraft.tags.BlockTags.NEEDS_IRON_TOOL))
            check("tier:iron" in ItemFacts.searchMetadata("minecraft:stone", stoneBlock.block))
            bindTags.invoke(holder, listOf(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE, net.minecraft.tags.BlockTags.NEEDS_DIAMOND_TOOL))
            check("tier:diamond" in ItemFacts.searchMetadata("minecraft:stone", stoneBlock.block))
            bindTags.invoke(holder, listOf(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE))
            check(ItemFacts.searchMetadata("minecraft:stone", stoneBlock.block).none { it.startsWith("tier:") })
        } finally {
            bindTags.invoke(holder, previousTags)
        }
        val stoneText = zone.hory.spotlight.ui.itemFactsText(ItemStack(Items.STONE), stoneBlock, "minecraft:stone").string
        check(stoneText.startsWith("Hardness: 1.5"))
        check("Blast resistance: 6.0" in stoneText && "minecraft:stone" in stoneText)
        check(zone.hory.spotlight.ui.itemFactsText(ItemStack(Items.STICK), null, "minecraft:stick").string.startsWith("Max stack:"))
        check(zone.hory.spotlight.ui.itemFactCards(ItemStack(Items.TORCH), ItemFacts.block("minecraft:torch")).any { it.label == "Light emission" && it.light == 14 })
        check(checkNotNull(ItemFacts.block("minecraft:torch")).light == 14)
        check(checkNotNull(ItemFacts.block("minecraft:bedrock")).hardness < 0)
        check(checkNotNull(ItemFacts.block("minecraft:water")).block.asItem() == Items.AIR)
        check(ItemFacts.block("missing:block") == null && ItemFacts.block("invalid id") == null)
        val apple = ItemStack(Items.APPLE)
        val food = FoodProperties.Builder().nutrition(4).saturationModifier(0.3f).build()
        check(kotlin.math.abs(food.saturation() - 2.4f) < 0.0001f)
        apple.set(DataComponents.FOOD, food)
        val facts = ItemFacts.describe(apple).map { it.string }
        check("Nutrition: 4 hunger points" in facts)
        check("Saturation: 2.4 points (before hunger cap)" in facts)
        check(ItemFacts.summary(apple) == "Hunger 4 · Saturation 2.4")
        apple.set(DataComponents.FOOD, FoodProperties.Builder().nutrition(6).saturationModifier(0.5f).build())
        check(ItemFacts.summary(apple) == "Hunger 6 · Saturation 6")
        apple.set(DataComponents.FOOD, food)
        check(ItemFacts.summary(ItemStack.EMPTY) == null)
        check(ItemFacts.describe(apple).any { it.string.startsWith("Consume duration:") })
        val sword = ItemStack(Items.DIAMOND_SWORD)
        check(ItemFacts.describe(sword).any { it.string.startsWith("Durability:") })
        check(ItemFacts.summary(sword)?.startsWith("Durability ") == true)
        check(ItemFacts.describe(sword).any { it.string.startsWith("Attribute bonus") })
        val disc = ItemStack(Items.MUSIC_DISC_13)
        check(ItemFacts.describe(disc).any { it.string.startsWith("Comparator output:") })
        val playable = disc.get(DataComponents.JUKEBOX_PLAYABLE)!!
        check(playable.song().isBound)
        val song = playable.song().value()
        check(ItemFacts.summary(disc) == ItemFacts.summary(disc.copy()))
        val seconds = song.lengthInSeconds().toInt()
        check(ItemFacts.summary(disc) == "Comparator ${song.comparatorOutput()} · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
        check(ItemFacts.describe(disc).any { it.string == "Track duration: ${song.lengthInSeconds().toInt()} seconds" })
        val flesh = ItemFacts.describe(ItemStack(Items.ROTTEN_FLESH)).map { it.string }
        check(flesh.any { it.startsWith("Effect:") && it.contains("hunger", true) && it.contains("80% chance") })
        check(ItemFacts.summary(ItemStack(Items.ROTTEN_FLESH))!!.contains("80%"))
        check(ItemFacts.summary(ItemStack(Items.PUFFERFISH))!!.contains("poison", true))
        val honey = ItemFacts.summary(ItemStack(Items.HONEY_BOTTLE))!!
        check(honey.contains("removes", true) && honey.contains("poison", true))
        check(ItemFacts.summary(ItemStack(Items.MILK_BUCKET)) == "clears all effects")
        check(ItemFacts.summary(ItemStack(Items.STICK)) == "Stack 64")
        check(ItemFacts.describe(ItemStack(Items.APPLE)).none { it.string.startsWith("Rarity:") })
        val puffer = ItemFacts.describe(ItemStack(Items.PUFFERFISH)).map { it.string }
        check(puffer.any { it.contains("poison", true) })
        check(puffer.any { it.contains("nausea", true) || it.contains("confusion", true) })
        check(ItemFacts.describe(ItemStack(Items.MILK_BUCKET)).any { it.string == "Clears all status effects" })
        check(ItemFacts.describe(ItemStack(Items.CHORUS_FRUIT)).any { it.string.startsWith("Random teleport within") })
        println("ItemFactsCheck passed: native facts, catalog summaries, offline wiki parsing and URL validation")
    }
}
