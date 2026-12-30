package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.tags.TagKey
import net.minecraft.data.registries.VanillaRegistries

import net.minecraft.server.Bootstrap
import net.minecraft.world.food.FoodProperties
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.enchantment.Enchantments
import net.minecraft.world.item.enchantment.ItemEnchantments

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
        val registries = VanillaRegistries.createLookup()
        val sharpness = registries.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS)
        val enchantments = ItemEnchantments.Mutable(ItemEnchantments.EMPTY).also { it.set(sharpness, 1) }.toImmutable()
        for ((item, component) in listOf(Items.DIAMOND_SWORD to DataComponents.ENCHANTMENTS,
            Items.ENCHANTED_BOOK to DataComponents.STORED_ENCHANTMENTS)) {
            val stack = ItemStack(item)
            check("is:enchanted" !in ItemFacts.searchMetadata(stack))
            stack.set(component, enchantments)
            check("is:enchanted" in ItemFacts.searchMetadata(stack))
            val live = checkNotNull(zone.hory.spotlight.ui.liveOperatorEntry(3, stack))
            check(live.id.startsWith("item:live/3:") && live.detail.contains("inspect only"))
            val filters = zone.hory.spotlight.core.SearchOperators.parse("!mod:minecraft is:enchanted").operators
            check(zone.hory.spotlight.core.SearchOperators.matches(live, filters))
            check(("is:enchanted" in ItemFacts.stackMetadata(stack, includeStored = false)) == (item == Items.DIAMOND_SWORD))
            stack.remove(component)
            check(zone.hory.spotlight.ui.liveOperatorEntry(3, stack) == null)
            check("is:enchanted" !in ItemFacts.searchMetadata(stack))
        }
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
        val itemHolder = Items.STONE.builtInRegistryHolder()
        val previousItemTags = itemHolder.tags().toList()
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
            val modTag = Identifier.parse("testmod:needs_netherite_tool")
            bindTags.invoke(holder, listOf(TagKey.create(Registries.BLOCK, modTag), net.minecraft.tags.BlockTags.LOGS))
            bindTags.invoke(itemHolder, listOf(TagKey.create(Registries.ITEM, Identifier.parse("other:rocks/smooth"))))
            val ordinary = ItemFacts.searchMetadata("minecraft:stone", stoneBlock.block)
            check(ordinary.none { it.startsWith("tier:") } && "tag:logs" in ordinary)
            val enriched = ItemFacts.operatorMetadata(ordinary, holder, "gray")
            check("tag:logs" !in enriched && "tag:minecraft:logs" in enriched && "tag:$modTag" in enriched)
            check("color:gray" in enriched && enriched.none { it.startsWith("tier:") })
            check(ItemFacts.operatorMetadata(emptyList(), itemHolder, null) == listOf("tag:other:rocks/smooth"))
        } finally {
            bindTags.invoke(holder, previousTags)
            bindTags.invoke(itemHolder, previousItemTags)
        }
        val stoneText = zone.hory.spotlight.ui.itemFactsText(ItemStack(Items.STONE), stoneBlock, "minecraft:stone").string
        check(stoneText.startsWith("Hardness: 1.5"))
        check("Blast resistance: 6.0" in stoneText && "minecraft:stone" in stoneText)
        check(zone.hory.spotlight.ui.itemFactsText(ItemStack(Items.STICK), null, "minecraft:stick").string.startsWith("Max stack:"))
        check(zone.hory.spotlight.ui.itemFactCards(ItemStack(Items.TORCH), ItemFacts.block("minecraft:torch")).any { it.label == "Light emission" && it.light == 14 })
        for ((stack, blockId) in listOf(ItemStack(Items.STONE) to "minecraft:stone",
            ItemStack(Items.STICK) to null, ItemStack.EMPTY to "minecraft:water")) {
            val block = blockId?.let(ItemFacts::block)
            val baseCards = zone.hory.spotlight.ui.itemFactCards(stack, block)
            val liveCards = zone.hory.spotlight.ui.itemFactCards(stack, block, blockId)
            val context = blockId?.let(ItemFacts::contextFacts).orEmpty()
            check(liveCards.size == baseCards.size + context.size)
            check(blockId == null || liveCards.size > baseCards.size)
            val text = zone.hory.spotlight.ui.itemFactsText(stack, block, blockId).string
            check(liveCards.all { "${it.label}: ${it.value}" in text })
            for (width in listOf(1, 299, 300, 480)) {
                val columns = if (width >= 300) 2 else 1
                val expected = 56 + ((liveCards.size + columns - 1) / columns) * 40
                check(zone.hory.spotlight.ui.itemFactsPreferredHeight(stack, width, blockId) == expected)
                if (!stack.isEmpty) check(zone.hory.spotlight.ui.itemFactsPreferredHeight(stack, width) == expected)
            }
        }
        check(zone.hory.spotlight.ui.itemFactsPreferredHeight(ItemStack.EMPTY, 300, "missing:block") == 56)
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
        sword.damageValue = 12
        check(ItemFacts.searchMetadata(sword) == listOf("stack:1", "durability:${sword.maxDamage}"))
        check("stack:64" in ItemFacts.searchMetadata(apple) && "is:food" in ItemFacts.searchMetadata(apple))
        check(ItemFacts.describe(sword).any { it.string.startsWith("Durability:") })
        check(ItemFacts.summary(sword)?.startsWith("Durability ") == true)
        check(ItemFacts.describe(sword).any { it.string.startsWith("Attribute bonus") })
        val disc = ItemStack(Items.MUSIC_DISC_13)
        check(ItemFacts.describe(disc).any { it.string.startsWith("Comparator output:") })
        val playable = disc.get(DataComponents.JUKEBOX_PLAYABLE)!!
        val songHolder = playable.song().unwrap(net.minecraft.data.registries.VanillaRegistries.createLookup()).orElseThrow()
        check(songHolder.isBound)
        val song = songHolder.value()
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
