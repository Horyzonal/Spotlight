package zone.hory.spotlight.platform

import net.minecraft.core.Holder
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.enchantment.Enchantments

object CustomEnchantmentsCheck {
    @JvmStatic fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        fun holder(value: net.minecraft.world.item.enchantment.Enchantment) = BuiltInRegistries.ENCHANTMENT.getHolderOrThrow(BuiltInRegistries.ENCHANTMENT.getResourceKey(value).orElseThrow())
        val sharpness = holder(Enchantments.SHARPNESS)
        val smite = holder(Enchantments.SMITE)
        for (text in listOf("1", "255", "001")) check(CustomEnchantments.parseLevel(text) == text.toInt())
        for (text in listOf("", "0", "256", "-1", "+1", " 1", "1.0", "١", "２", "2147483648")) check(CustomEnchantments.parseLevel(text) == null)
        for (item in listOf(Items.STONE, Items.DIAMOND_SWORD, Items.ENCHANTED_BOOK)) {
            val source = ItemStack(item)
            source.setHoverName(net.minecraft.network.chat.Component.literal("Keep name"))
            source.getOrCreateTag().putString("opaque", "Keep NBT")
            val before = source.copy()
            val changed = CustomEnchantments.build(source, mapOf(sharpness to 255, smite to 254))
            check(CustomEnchantments.enchantments(changed)[sharpness.value()] == 255)
            check(CustomEnchantments.enchantments(changed)[smite.value()] == 254)
            check(changed.hoverName.string == "Keep name" && changed.tag!!.getString("opaque") == "Keep NBT")
            check(ItemStack.matches(source, before))
            val lowered = CustomEnchantments.build(changed, mapOf(sharpness to 1))
            check(CustomEnchantments.enchantments(lowered)[sharpness.value()] == 1)
            check(CustomEnchantments.enchantments(lowered)[smite.value()] == 254)
            check(ItemStack.matches(lowered, ItemStack.of(lowered.save(CompoundTag()))))
            for (invalid in listOf(0, -1, 256, Int.MAX_VALUE)) check(runCatching { CustomEnchantments.build(source, mapOf(sharpness to invalid)) }.isFailure)
        }
        check(sharpness.value().maxLevel == 5)
        check(runCatching { CustomEnchantments.build(ItemStack.EMPTY, emptyMap()) }.isFailure)
        val held = ItemStack(Items.DIAMOND_SWORD)
        val selection = CustomEnchantments.HeldSelection(2, held)
        selection.requireMatches(2, held.copy())
        check(!selection.matches(3, held.copy()))
        check(!selection.matches(2, ItemStack(Items.STONE)))
        check(!CustomEnchantments.HeldSelection(-1, held).matches(-1, held))
        check(!CustomEnchantments.HeldSelection(9, held).matches(9, held))
        check(runCatching { selection.requireMatches(3, held); error("write reached") }.exceptionOrNull() is IllegalStateException)
        held.damageValue++
        check(!selection.matches(2, held))
        val sword = CustomEnchantments.build(ItemStack(Items.DIAMOND_SWORD), mapOf(sharpness to 255, smite to 254))
        val removed = CustomEnchantments.buildWithout(sword, sharpness)
        check((CustomEnchantments.enchantments(removed)[sharpness.value()] ?: 0) == 0)
        check(CustomEnchantments.enchantments(removed)[smite.value()] == 254)
        check(ItemStack.matches(sword, CustomEnchantments.build(sword, emptyMap())))
        check(runCatching { CustomEnchantments.buildWithout(ItemStack.EMPTY, sharpness) }.isFailure)
        val emptied = CustomEnchantments.buildWithout(CustomEnchantments.build(ItemStack(Items.STONE), mapOf(sharpness to 3)), sharpness)
        check(CustomEnchantments.enchantments(emptied).isEmpty())
        val dupBook = CustomEnchantments.duplicatedBook(sword)
        check(dupBook.`is`(Items.ENCHANTED_BOOK))
        check(CustomEnchantments.enchantments(dupBook)[sharpness.value()] == 255)
        check(CustomEnchantments.enchantments(dupBook)[smite.value()] == 254)
        check(runCatching { CustomEnchantments.duplicatedBook(ItemStack(Items.STONE)) }.isFailure)
        for (stack in listOf(removed, emptied, dupBook)) {
            ClientItemStorage.validateStack(stack)
            check(ItemStack.matches(stack, ItemStack.of(stack.save(CompoundTag()))))
        }
        println("CustomEnchantmentsCheck passed: 1..255, native NBT, books, unsafe combinations, replacement, removal, duplicate-to-book, copy isolation and validation")
    }
}
