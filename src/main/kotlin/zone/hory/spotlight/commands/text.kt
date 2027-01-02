package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CreativeText
import zone.hory.spotlight.ui.TextEditorScreen
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

internal fun registerText() {
    fun heldItemUnavailable(): String? = zone.hory.spotlight.platform.worldUnavailable()
        ?: if (Minecraft.getInstance().player?.mainHandItem?.isEmpty != false) "Hold an item" else null
    listOf(
        Triple("item_dyed_color", "Change held item dye color", "dyed_color"),
        Triple("item_glint", "Change held item glint", "glint"),
        Triple("make_edible", "Make held item edible", "edible"),
        Triple("item_model", "Edit held item model", "item_model"),
        Triple("item_stack_size", "Edit held item stack size", "stack_size"),
        Triple("item_durability", "Edit held item durability", "durability"),
    ).forEach { (id, title, kind) ->
        val description = when (kind) {
            "dyed_color" -> "Choose a color for a dyeable item."
            "glint" -> "Set visual glint without adding enchantments."
            "edible" -> "Make consumable; configure food, consume time, and effects."
            "item_model" -> "Choose an item model. Custom models need a resource pack."
            "stack_size" -> "Change the stack limit, not visual size."
            "durability" -> "Change damage and maximum durability."
            else -> "Prevent durability loss."
        }
        fun unavailable(): String? = heldItemUnavailable() ?: itemActionUnavailable(requireNotNull(Minecraft.getInstance().player).mainHandItem, kind)
        registerCommand(id, title, description, unavailable = ::unavailable) {
            unavailable()?.let { error(it) }
            val client = Minecraft.getInstance()
            zone.hory.spotlight.ui.openItemQuickEdit(client.gui.screen(), zone.hory.spotlight.platform.ItemNbtEditor.capture(), kind)
        }
    }
    listOf(
        listOf("item_gliding", "Toggle held item gliding", "gliding", "Gliding", "Enable gliding on chest equipment; requires server support."),
        listOf("item_tooltip", "Toggle held item tooltip", "tooltip", "Tooltip", "Show or hide the held item’s tooltip."),
        listOf("item_always_edible", "Toggle always edible", "always_edible", "Always edible", "Allow eating when full; requires food data."),
        listOf("item_consume_particles", "Toggle consumption particles", "consume_particles", "Consumption particles", "Show or hide particles; requires consumption data."),
    ).forEach { (id, title, flag, label, description) ->
        fun unavailable(): String? {
            heldItemUnavailable()?.let { return it }
            val client = Minecraft.getInstance()
            if (client.player?.abilities?.instabuild != true) return "Creative mode required"
            if (client.player?.containerMenu !== client.player?.inventoryMenu) return "Close the open container first"
            if (client.player?.containerMenu?.carried?.isEmpty != true) return "Clear the carried stack first"
            itemActionUnavailable(requireNotNull(client.player).mainHandItem, flag)?.let { return it }
            val required = when (flag) { "always_edible" -> "minecraft:food"; "consume_particles" -> "minecraft:consumable"; else -> null }
            if (required != null) return runCatching {
                val session = zone.hory.spotlight.platform.ItemNbtEditor.capture()
                if (session.componentValue(session.originalText, required) == null) "Held item needs " + required.removePrefix("minecraft:") + " first" else null
            }.getOrElse { it.message ?: "Item data unavailable" }
            return null
        }
        registerCommand(id, title, description + " Applies immediately.", unavailable = ::unavailable) {
            unavailable()?.let { error(it) }
            val session = zone.hory.spotlight.platform.ItemNbtEditor.capture()
            val (next, enabled) = session.toggleFlag(session.originalText, flag)
            session.apply(next)
            zone.hory.spotlight.platform.notifySpotlight(label + if (enabled) " enabled" else " disabled")
        }
    }
    registerCommand("nbt_editor", "Item NBT & components editor", "Edit held-item data and components.", unavailable = ::heldItemUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(zone.hory.spotlight.ui.ItemNbtTreeScreen(client.gui.screen(), zone.hory.spotlight.platform.ItemNbtEditor.capture()))
    }
    registerCommand("text_editor", "Text editor", "Format text with colors, gradients, and styles.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(TextEditorScreen(client.gui.screen()))
    }
    registerCommand("copy_item_data", "Copy held item JSON", "Copy the held item’s data and count.", unavailable = ::heldItemUnavailable) {
        val client = Minecraft.getInstance()
        zone.hory.spotlight.platform.SpotlightClipboard.copy(CreativeText.copyItemData())
        client.gui.hud.chat.addClientSystemMessage(Component.literal("Held item JSON copied"))
    }
    registerCommand("clear_item_name", "Clear held item name", "Remove the held item’s custom name.", unavailable = ::heldItemUnavailable) {
        CreativeText.clearName()
        Minecraft.getInstance().gui.hud.chat.addClientSystemMessage(Component.literal("Item name clear requested"))
    }
    registerCommand("clear_item_lore", "Clear held item lore", "Remove the held item’s lore.", unavailable = ::heldItemUnavailable) {
        CreativeText.clearLore()
        Minecraft.getInstance().gui.hud.chat.addClientSystemMessage(Component.literal("Item lore clear requested"))
    }
}

internal fun itemActionUnavailable(stack: net.minecraft.world.item.ItemStack, kind: String): String? {
    if (stack.isEmpty) return "Hold an item"
    return when (kind) {
        "dyed_color" -> if (stack.`is`(net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.ITEM,
            net.minecraft.resources.Identifier.parse("minecraft:cauldron_can_remove_dye")))) null else "Held item does not support dye; custom model data can be edited in the NBT editor"
        "durability", "unbreakable" -> if (stack.maxDamage > 0) null else "Held item has no durability"
        "gliding" -> if (stack.has(net.minecraft.core.component.DataComponents.GLIDER) ||
            stack.get(net.minecraft.core.component.DataComponents.EQUIPPABLE)?.slot() == net.minecraft.world.entity.EquipmentSlot.CHEST) null
            else "Held item must be equippable in the chest slot; configure equipment in the NBT editor first"
        else -> null
    }
}
