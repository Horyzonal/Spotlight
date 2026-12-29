package zone.hory.spotlight.ui

import zone.hory.spotlight.core.Entry
import net.minecraft.SharedConstants
import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.network.chat.Component
import net.minecraft.server.Bootstrap
import net.minecraft.tags.EnchantmentTags

import net.minecraft.world.SimpleContainer
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.Enchantments
import net.minecraft.world.item.enchantment.ItemEnchantments

object EnchantmentCompatibilityCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(enchantmentSupport(true, true, true) == EnchantmentSupport.EMPTY)
        check(enchantmentSupport(false, false, true) == EnchantmentSupport.UNSUPPORTED)
        check(enchantmentSupport(false, true, false) == EnchantmentSupport.COMPATIBLE)
        check(enchantmentSupport(false, true, true) == EnchantmentSupport.PRIMARY)
        check(EnchantmentSupport.entries.map { it.label }.toSet().size == 4)
        for (width in listOf(1, 160, 320, 440, 448, 640, 920, 1600)) {
            val layout = EnchantmentCardLayout(width)
            check(layout.columns in 1..4)
            if (width <= 440) check(layout.columns == 1)
            for (count in listOf(0, 1, 3, 17, 43)) {
                for (index in 0 until count) {
                    check(layout.x(index) >= 0)
                    check(layout.x(index) + layout.cellWidth <= width)
                    check(layout.y(index) + 74 <= layout.contentHeight(count))
                    if (index >= layout.columns) check(layout.y(index) == layout.y(index - layout.columns) + 78)
                }
                if (count == 0) check(layout.contentHeight(count) == 0)
            }
        }
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val registries = VanillaRegistries.createWorldLookup()
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
        val metadataFailures = BuiltInRegistries.ITEM.filter { it != Items.AIR }.mapNotNull { item ->
            runCatching { zone.hory.spotlight.platform.indexedInventoryItem(0, ItemStack(item), registries) }
                .exceptionOrNull()?.let { "${BuiltInRegistries.ITEM.getKey(item)}: $it" }
        }
        check(metadataFailures.isEmpty()) { metadataFailures.joinToString("\n") }
        val failedSlots = mutableListOf<Int>()
        val partial = zone.hory.spotlight.platform.indexedInventoryItems(
            listOf(0 to ItemStack(Items.STONE, 8), 1 to ItemStack(Items.DIAMOND, 3)),
            convert = { slot, stack ->
                if (slot == 0) error("Unsupported component fixture")
                zone.hory.spotlight.platform.indexedInventoryItem(slot, stack, registries)
            }, failed = { slot, _ -> failedSlots += slot },
        )
        check(failedSlots == listOf(0) && partial.size == 2)
        check(partial[0].id == "minecraft:stone" && partial[0].count == 8 && partial[0].components.isEmpty())
        check(partial[1].id == "minecraft:diamond" && partial[1].count == 3)
        val registry = registries.lookupOrThrow(Registries.ENCHANTMENT)
        val sharpness = registry.getOrThrow(Enchantments.SHARPNESS)
        val smite = registry.getOrThrow(Enchantments.SMITE)
        val unbreaking = registry.getOrThrow(Enchantments.UNBREAKING)
        // World lookup omits datapack tags. Bind only conflict fixture tags; runtime uses server-bound holders.
        val bindTags = Holder.Reference::class.java.getDeclaredMethod("bindTags", Collection::class.java).also { it.isAccessible = true }
        registry.listElements().forEach { holder ->
            bindTags.invoke(holder, if (holder == sharpness || holder == smite) listOf(EnchantmentTags.DAMAGE_EXCLUSIVE) else emptyList<Any>())
        }
        val sword = ItemStack(Items.DIAMOND_SWORD)
        sword.set(DataComponents.ENCHANTMENTS, ItemEnchantments.Mutable(ItemEnchantments.EMPTY).also {
            it.set(smite, 3)
            it.set(unbreaking, 2)
        }.toImmutable())
        val before = sword.copy()
        val indexed = checkNotNull(zone.hory.spotlight.platform.indexedInventoryItem(4, sword, registries))
        check(indexed.id == "minecraft:diamond_sword" && indexed.slot == 4 && indexed.maxDamage == sword.maxDamage)
        check(indexed.enchantments.any { "minecraft:smite" in it && "3" in it })
        check(indexed.components.any { it.startsWith("minecraft:enchantments=") })
        check(zone.hory.spotlight.platform.indexedInventoryItem(1, ItemStack.EMPTY, registries) == null)
        check(indexed.variant == zone.hory.spotlight.platform.indexedInventoryItem(1, sword.copyWithCount(2), registries)?.variant)
        check(indexed.variant != zone.hory.spotlight.platform.indexedInventoryItem(1, ItemStack(Items.DIAMOND_SWORD), registries)?.variant)
        val used = sword.copy().also { it.damageValue = 1500 }
        val worn = checkNotNull(zone.hory.spotlight.platform.indexedInventoryItem(5, used, registries))
        val indexedSource = zone.hory.spotlight.core.InventorySource("player", "Player", "minecraft:overworld", observedAt = 1, items = listOf(indexed, worn), live = true)
        check(zone.hory.spotlight.core.InventorySearch.search("ench:smite component:enchantments", listOf(indexedSource)).size == 2)
        check(zone.hory.spotlight.core.InventorySearch.search("is:low_durability", listOf(indexedSource)).single().item == worn)
        check(ItemStack.matches(sword, before))
        val inventory = SimpleContainer(41).apply {
            setItem(0, ItemStack(Items.STONE, 8))
            setItem(9, ItemStack(Items.DIAMOND_SWORD))
            setItem(40, sword.copy())
        }
        val inventoryBefore = (0 until inventory.containerSize).map { inventory.getItem(it).copy() }
        val found = paletteInventoryMatches(inventory, "minecraft:diamond_sword")
        check(found.map { it.slot } == listOf(9, 40))
        val highlighted = found.mapTo(mutableSetOf()) { it.slot }
        val matchingSlot = net.minecraft.world.inventory.Slot(inventory, 9, 8, 84, net.minecraft.world.inventory.Slot.Section.INVENTORY).also { it.index = 10 }
        check(paletteInventorySlotMatches(matchingSlot, inventory, highlighted))
        check(!paletteInventorySlotMatches(net.minecraft.world.inventory.Slot(inventory, 0, 8, 142, net.minecraft.world.inventory.Slot.Section.HOTBAR), inventory, highlighted))
        check(!paletteInventorySlotMatches(net.minecraft.world.inventory.Slot(SimpleContainer(41), 9, 8, 84, net.minecraft.world.inventory.Slot.Section.CONTAINER), inventory, highlighted))
        val inactiveSlot = object : net.minecraft.world.inventory.Slot(inventory, 9, 8, 84, net.minecraft.world.inventory.Slot.Section.INVENTORY) {
            override fun isActive() = false
        }
        check(!paletteInventorySlotMatches(inactiveSlot, inventory, highlighted))
        check(!paletteInventorySlotMatches(matchingSlot, inventory, emptySet()))
        check(found.sumOf { it.stack.count } == 2)
        check(found.first().label == "Inventory 1")
        check(found.all { "slot ${it.slot}" in it.description && "×1" in it.description && it.id == "minecraft:diamond_sword" })
        check(paletteInventoryMatches(inventory, "item:minecraft:diamond_sword").map { it.slot } == listOf(9, 40))
        check(paletteInventoryMatches(inventory, "  DIAMOND SWORD  ").map { it.slot } == listOf(9, 40))
        check(paletteInventoryMatches(inventory, "diamond").isEmpty()) // The diamond item ID is not a sword-name prefix.
        check(paletteInventoryMatches(inventory, "diamon").size == 2)
        check(paletteInventoryMatches(inventory, "").size == 3)
        check(paletteInventoryMatches(inventory, "  ").size == 3)
        check(paletteInventoryMatches(inventory, "missing:item").isEmpty())
        check(paletteInventoryMatches(inventory, "minecraft:air").isEmpty())
        check(paletteInventoryMatches(null, "stone").isEmpty())
        check(paletteInventoryMatches(SimpleContainer(0), "").isEmpty())
        check((0 until inventory.containerSize).all { ItemStack.matches(inventoryBefore[it], inventory.getItem(it)) })
        check(found.last().stack !== inventory.getItem(40))
        check(ItemStack.matches(found.last().stack, sword))
        found.last().stack.count = 7
        check(inventory.getItem(40).count == 1)
        check(paletteInventoryMatches(inventory, "minecraft:stone").single().label == "Hotbar 1")
        inventory.setItem(1, ItemStack(Items.REDSTONE, 16))
        check(paletteInventoryMatches(inventory, "stone").map { it.slot } == listOf(0)) // Known IDs are exact, not substring matches.
        inventory.setItem(0, ItemStack(Items.STONE, 12))
        check(paletteInventoryMatches(inventory, "minecraft:stone").single().stack.count == 12)
        inventory.setItem(0, ItemStack.EMPTY)
        check(paletteInventoryMatches(inventory, "minecraft:stone").isEmpty())
        inventory.getItem(9).set(DataComponents.CUSTOM_NAME, Component.literal("Treasure Cutter"))
        check(paletteInventoryMatches(inventory, "treasure cutter").single().slot == 9)
        check(paletteInventoryMatches(inventory, "diamond sword").map { it.slot } == listOf(9, 40))
        check(found.first().stack.hoverName.string != "Treasure Cutter")
        val equipmentSlots = Inventory.EQUIPMENT_SLOT_MAPPING.keys.toIntArray()
        val equipment = SimpleContainer(equipmentSlots.max() + 1).apply {
            for (slot in equipmentSlots) setItem(slot, ItemStack(Items.STONE))
        }
        val equipped = paletteInventoryMatches(equipment, "stone")
        check(equipped.size == equipmentSlots.size)
        check(equipped.all { it.label == Inventory.EQUIPMENT_SLOT_MAPPING[it.slot]?.serializedName })
        check(equipped.map { it.label }.toSet().size == equipped.size)
        // Restore the shared fixture used by the existing Quick Look checks.
        for (slot in inventoryBefore.indices) inventory.setItem(slot, inventoryBefore[slot].copy())
        val entry = Entry("item:minecraft:diamond_sword", "Diamond Sword")
        val details = paletteDetailsText(entry, sword, "Inspect", inventory, registries)
        check("Durability:" in details && "minecraft:enchantments = " in details && "minecraft:smite" in details)
        check("slot 9) ×1" in details && "slot 40) ×1" in details && "Total: 2" in details && "slot 0)" !in details)
        check("Join a world" in paletteDetailsText(entry, sword, "", null, null))
        val fallback = paletteDetailsText(Entry("setting:grid", "Grid", "Toggle grid"), null, "ON", null, null)
        check("setting:grid" in fallback && "Toggle grid" in fallback && "ON" in fallback && "Components" !in fallback)
        val card = enchantmentCard(sharpness, sword)
        check(card.support == enchantmentSupport(false, sharpness.value().isSupportedItem(sword), sharpness.value().isPrimaryItem(sword)))
        check(card.conflicts == listOf(smite))
        check(!Enchantment.areCompatible(sharpness, smite))
        check(Enchantment.areCompatible(sharpness, unbreaking))
        check(card.matches("minecraft:sharpness"))
        check(card.copy(support = EnchantmentSupport.PRIMARY).matches("compatible"))
        check(card.copy(support = EnchantmentSupport.PRIMARY).matches("PRIMARY"))
        check(card.matches("conflicts"))
        check(!card.copy(support = EnchantmentSupport.PRIMARY).matches("not supported"))
        check(card.details.contains("Weight ${sharpness.value().weight}"))
        check(card.details.contains("Levels 1–5"))
        check(enchantmentCard(smite, sword).conflicts.isEmpty()) // Existing enchantment is not its own conflict.
        check(enchantmentCard(sharpness, ItemStack.EMPTY).support == EnchantmentSupport.EMPTY)
        check(enchantmentCard(sharpness, ItemStack(Items.STONE)).support == EnchantmentSupport.UNSUPPORTED)
        check(enchantmentCard(sharpness, ItemStack(Items.STONE)).matches("not supported"))
        val book = enchantmentBook(sharpness)
        check(book.`is`(Items.ENCHANTED_BOOK))
        check(book.get(DataComponents.STORED_ENCHANTMENTS)?.getLevel(sharpness) == sharpness.value().maxLevel)
        check(book.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty)
        check(enchantmentCard(smite, book).conflicts == listOf(sharpness))
        check(ItemStack.matches(sword, before))
        registry.listElements().forEach { holder ->
            val value = holder.value()
            for (stack in listOf(sword, ItemStack(Items.DIAMOND_AXE), ItemStack(Items.BOW), ItemStack.EMPTY)) {
                check(enchantmentCard(holder, stack).support == enchantmentSupport(stack.isEmpty,
                    value.isSupportedItem(stack), value.isPrimaryItem(stack)))
            }
        }
        val multishot = registry.getOrThrow(Enchantments.MULTISHOT)
        val bow = ItemStack(Items.BOW)
        check(enchantmentCard(multishot, bow).support ==
            enchantmentSupport(false, multishot.value().isSupportedItem(bow), multishot.value().isPrimaryItem(bow)))
        println("Enchantment compatibility and inventory: native rules, search, exact IDs, slot labels/counts, live snapshots and read-only stacks passed")
    }
}
